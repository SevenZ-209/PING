package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.support.MutableClock;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(FriendManagementBlockIntegrationTest.ClockConfiguration.class)
class FriendManagementBlockIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant NOW = Instant.parse(
            "2026-02-02T00:00:00.123456789Z"
    );

    private static final Instant DB_NOW = NOW.truncatedTo(ChronoUnit.MICROS);

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock friendManagementBlockTestClock() {
            return new MutableClock(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private FriendManagementService friendManagementService;

    @Autowired
    private FriendRequestService friendRequestService;

    @MockitoSpyBean
    private UserBlockRepository userBlockRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock clock;

    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void resetClock() {
        clock.setInstant(NOW);
    }

    @AfterEach
    void cleanup() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void block_strangerIsDirectionalAndRepeatedCallPreservesTimestamp() {
        UUID actorId = createEligibleUser();
        UUID targetId = createEligibleUser();

        friendManagementService.block(actorId, targetId);
        BlockRow original = blockRow(actorId, targetId);
        clock.setInstant(DB_NOW.plusSeconds(60));

        friendManagementService.block(actorId, targetId);

        assertThat(blockRow(actorId, targetId)).isEqualTo(original);
        assertThat(original.createdAt()).isEqualTo(DB_NOW);
        assertThat(blockCount(actorId, targetId)).isEqualTo(1);
        assertThat(blockCount(targetId, actorId)).isZero();
        assertThat(friendshipCount(actorId, targetId)).isZero();
        assertThat(requestCount(actorId, targetId)).isZero();
    }

    @Test
    void block_activeFriendEndsHistoryAndPreventsSendBothDirections() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        UUID friendshipId = friendRequestService.accept(
                recipientId,
                requestId
        );
        RequestRow acceptedBefore = requestRow(requestId);
        clock.setInstant(DB_NOW.plusSeconds(30));

        friendManagementService.block(requesterId, recipientId);

        FriendshipRow friendship = friendshipRow(friendshipId);
        assertThat(friendship.endedAt()).isEqualTo(DB_NOW.plusSeconds(30));
        assertThat(friendship.endedBy()).isEqualTo(requesterId);
        assertThat(friendship.endReason()).isEqualTo("BLOCKED");
        assertThat(requestRow(requestId)).isEqualTo(acceptedBefore);
        assertThat(blockRow(requesterId, recipientId).createdAt())
                .isEqualTo(friendship.endedAt());
        assertThat(activeFriendshipCount(requesterId, recipientId)).isZero();
        assertRequestReason(
                () -> friendRequestService.send(requesterId, recipientId),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );
        assertRequestReason(
                () -> friendRequestService.send(recipientId, requesterId),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        friendManagementService.unblock(requesterId, recipientId);

        assertThat(friendshipRow(friendshipId)).isEqualTo(friendship);
        assertThat(requestRow(requestId)).isEqualTo(acceptedBefore);
        assertThat(activeFriendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void block_closesOutgoingPendingRequestWithSharedTimestamp() {
        assertPendingBlockDirection(false);
    }

    @Test
    void block_closesIncomingPendingRequestWithSharedTimestamp() {
        assertPendingBlockDirection(true);
    }

    @Test
    void block_mutualDirectionsCoexistAndUnblockOnlyOutgoingDirection() {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();
        friendManagementService.block(firstId, secondId);
        BlockRow forward = blockRow(firstId, secondId);
        clock.setInstant(DB_NOW.plusSeconds(10));
        friendManagementService.block(secondId, firstId);
        BlockRow reverse = blockRow(secondId, firstId);

        friendManagementService.unblock(firstId, secondId);
        friendManagementService.unblock(firstId, secondId);

        assertThat(blockCount(firstId, secondId)).isZero();
        assertThat(blockRow(secondId, firstId)).isEqualTo(reverse);
        assertThat(reverse.createdAt()).isAfter(forward.createdAt());
        assertRequestReason(
                () -> friendRequestService.send(firstId, secondId),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        friendManagementService.unblock(secondId, firstId);
        UUID requestId = friendRequestService.send(firstId, secondId);

        assertThat(requestRow(requestId).status()).isEqualTo("PENDING");
    }

    @Test
    void unblock_missingTargetSucceedsWhenActorExists() {
        UUID actorId = createEligibleUser();
        UUID missingTargetId = UUID.randomUUID();

        friendManagementService.unblock(actorId, missingTargetId);

        assertThat(blockCount(actorId, missingTargetId)).isZero();
    }

    @Test
    void block_missingActorAndTargetUseApprovedFailures() {
        UUID existingId = createEligibleUser();
        UUID missingId = UUID.randomUUID();

        assertManagementReason(
                () -> friendManagementService.block(missingId, existingId),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertManagementReason(
                () -> friendManagementService.block(existingId, missingId),
                FriendManagementFailureReason.TARGET_UNAVAILABLE
        );

        assertThat(blockCount(missingId, existingId)).isZero();
        assertThat(blockCount(existingId, missingId)).isZero();
    }

    @Test
    void block_unverifiedAndNonOnboardedAccountsAreEligible() {
        UUID actorId = createUser(false, false);
        UUID targetId = createUser(false, false);

        friendManagementService.block(actorId, targetId);

        assertThat(blockRow(actorId, targetId).createdAt()).isEqualTo(DB_NOW);
    }

    @Test
    void block_preservesTerminalRequestHistory() {
        UUID actorId = createEligibleUser();
        UUID targetId = createEligibleUser();
        Instant resolvedAt = DB_NOW.minus(Duration.ofHours(30));
        UUID declinedId = insertRequest(
                actorId,
                targetId,
                "DECLINED",
                resolvedAt.minusSeconds(1),
                resolvedAt
        );
        RequestRow history = requestRow(declinedId);

        friendManagementService.block(actorId, targetId);

        assertThat(requestRow(declinedId)).isEqualTo(history);
        assertThat(blockCount(actorId, targetId)).isEqualTo(1);
    }

    @Test
    void blockAndUnblockPreserveDirectionalDeclineCooldownTimeline() {
        UUID actorId = createEligibleUser();
        UUID targetId = createEligibleUser();
        Instant declinedAt = DB_NOW.minus(Duration.ofHours(1));
        UUID declinedId = insertRequest(
                actorId,
                targetId,
                "DECLINED",
                declinedAt.minusSeconds(1),
                declinedAt
        );
        RequestRow declineHistory = requestRow(declinedId);

        friendManagementService.block(actorId, targetId);
        friendManagementService.unblock(actorId, targetId);
        clock.setInstant(declinedAt.plus(Duration.ofHours(24)).minusNanos(1_000));

        assertRequestReason(
                () -> friendRequestService.send(actorId, targetId),
                FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE
        );
        assertThat(requestRow(declinedId)).isEqualTo(declineHistory);

        clock.setInstant(declinedAt.plus(Duration.ofHours(24)));
        UUID requestId = friendRequestService.send(actorId, targetId);

        assertThat(requestRow(requestId).createdAt())
                .isEqualTo(declinedAt.plus(Duration.ofHours(24)));
        assertThat(requestRow(declinedId)).isEqualTo(declineHistory);
    }

    @Test
    void block_activeFriendRollbackRestoresFriendshipAndRemovesBlock() {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();
        UUID friendshipId = insertFriendship(
                firstId,
                secondId,
                DB_NOW.minusSeconds(60)
        );
        FriendshipRow originalFriendship = friendshipRow(friendshipId);
        AtomicBoolean mutationsReachedDatabase = new AtomicBoolean();
        DataIntegrityViolationException failure = controlledFailure();

        doAnswer(invocation -> {
            entityManager.flush();
            FriendshipRow inTransaction = friendshipRow(friendshipId);
            mutationsReachedDatabase.set(
                    "BLOCKED".equals(inTransaction.endReason())
                            && blockCount(firstId, secondId) == 1
            );
            throw failure;
        }).when(userBlockRepository).flush();

        assertThatThrownBy(() ->
                friendManagementService.block(firstId, secondId)
        ).isSameAs(failure);

        assertThat(mutationsReachedDatabase).isTrue();
        assertThat(friendshipRow(friendshipId))
                .isEqualTo(originalFriendship);
        assertThat(activeFriendshipCount(firstId, secondId)).isEqualTo(1);
        assertThat(blockCount(firstId, secondId)).isZero();
    }

    @Test
    void block_pendingRequestRollbackRestoresPendingAndRemovesBlock() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        AtomicBoolean mutationsReachedDatabase = new AtomicBoolean();
        DataIntegrityViolationException failure = controlledFailure();

        doAnswer(invocation -> {
            entityManager.flush();
            RequestRow inTransaction = requestRow(requestId);
            mutationsReachedDatabase.set(
                    "BLOCKED".equals(inTransaction.status())
                            && blockCount(requesterId, recipientId) == 1
            );
            throw failure;
        }).when(userBlockRepository).flush();

        assertThatThrownBy(() ->
                friendManagementService.block(requesterId, recipientId)
        ).isSameAs(failure);

        assertThat(mutationsReachedDatabase).isTrue();
        assertThat(requestRow(requestId).status()).isEqualTo("PENDING");
        assertThat(requestRow(requestId).resolvedAt()).isNull();
        assertThat(blockCount(requesterId, recipientId)).isZero();
    }

    @Test
    void unblock_flushedDeleteRollbackRestoresOnlyIntendedRow() {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();
        UUID unrelatedId = createEligibleUser();
        insertBlock(firstId, secondId, DB_NOW.minusSeconds(30));
        insertBlock(secondId, firstId, DB_NOW.minusSeconds(20));
        insertBlock(firstId, unrelatedId, DB_NOW.minusSeconds(10));
        BlockRow forward = blockRow(firstId, secondId);
        BlockRow reverse = blockRow(secondId, firstId);
        BlockRow unrelated = blockRow(firstId, unrelatedId);
        AtomicBoolean deleteReachedDatabase = new AtomicBoolean();
        DataIntegrityViolationException failure = controlledFailure();

        doAnswer(invocation -> {
            entityManager.flush();
            deleteReachedDatabase.set(
                    blockCount(firstId, secondId) == 0
                            && blockCount(secondId, firstId) == 1
                            && blockCount(firstId, unrelatedId) == 1
            );
            throw failure;
        }).when(userBlockRepository).flush();

        assertThatThrownBy(() ->
                friendManagementService.unblock(firstId, secondId)
        ).isSameAs(failure);

        assertThat(deleteReachedDatabase).isTrue();
        assertThat(blockRow(firstId, secondId)).isEqualTo(forward);
        assertThat(blockRow(secondId, firstId)).isEqualTo(reverse);
        assertThat(blockRow(firstId, unrelatedId)).isEqualTo(unrelated);
    }

    @Test
    void repeatedExactDirectionBlock_preservesFriendshipTerminationHistory() {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();
        UUID friendshipId = insertFriendship(
                firstId,
                secondId,
                DB_NOW.minusSeconds(60)
        );

        friendManagementService.block(firstId, secondId);
        FriendshipRow terminated = friendshipRow(friendshipId);
        BlockRow block = blockRow(firstId, secondId);

        clock.setInstant(NOW.plusSeconds(60));
        friendManagementService.block(firstId, secondId);

        assertThat(friendshipRow(friendshipId)).isEqualTo(terminated);
        assertThat(blockRow(firstId, secondId)).isEqualTo(block);
    }

    private void assertPendingBlockDirection(boolean reverseRequest) {
        UUID actorId = createEligibleUser();
        UUID targetId = createEligibleUser();
        UUID requesterId = reverseRequest ? targetId : actorId;
        UUID recipientId = reverseRequest ? actorId : targetId;
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        RequestRow before = requestRow(requestId);
        clock.setInstant(DB_NOW.plusSeconds(15));

        friendManagementService.block(actorId, targetId);

        RequestRow after = requestRow(requestId);
        BlockRow block = blockRow(actorId, targetId);
        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.requesterId()).isEqualTo(before.requesterId());
        assertThat(after.recipientId()).isEqualTo(before.recipientId());
        assertThat(after.createdAt()).isEqualTo(before.createdAt());
        assertThat(after.status()).isEqualTo("BLOCKED");
        assertThat(after.resolvedAt()).isEqualTo(DB_NOW.plusSeconds(15));
        assertThat(block.createdAt()).isEqualTo(after.resolvedAt());

        friendManagementService.unblock(actorId, targetId);

        assertThat(requestRow(requestId)).isEqualTo(after);
        assertThat(activeFriendshipCount(actorId, targetId)).isZero();
    }

    private UUID createEligibleUser() {
        return createUser(true, true);
    }

    private UUID createUser(boolean verified, boolean onboarded) {
        UUID userId = UUID.randomUUID();
        Instant createdAt = NOW.minus(Duration.ofDays(10));

        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    created_at, updated_at, email_verified_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :createdAt, :createdAt, :verifiedAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", "Test User")
                .param("createdAt", dbTime(createdAt))
                .param(
                        "verifiedAt",
                        verified ? dbTime(createdAt) : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .update();
        if (onboarded) {
            jdbcClient.sql("""
                    INSERT INTO user_profiles (user_id, username)
                    VALUES (:userId, :username)
                    """)
                    .param("userId", userId)
                    .param("username", "u" + userId.toString()
                            .replace("-", "").substring(0, 20))
                    .update();
        }

        createdUserIds.add(userId);
        return userId;
    }

    private UUID insertFriendship(
            UUID firstId,
            UUID secondId,
            Instant createdAt
    ) {
        UUID friendshipId = UUID.randomUUID();
        UserPair pair = UserPair.of(firstId, secondId);

        jdbcClient.sql("""
                INSERT INTO friendships (
                    id, user_low_id, user_high_id, created_at
                ) VALUES (
                    :id, :lowId, :highId, :createdAt
                )
                """)
                .param("id", friendshipId)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .param("createdAt", dbTime(createdAt))
                .update();

        return friendshipId;
    }

    private UUID insertRequest(
            UUID requesterId,
            UUID recipientId,
            String status,
            Instant createdAt,
            Instant resolvedAt
    ) {
        UUID requestId = UUID.randomUUID();

        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id,
                    status, created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId,
                    :status, :createdAt, :resolvedAt
                )
                """)
                .param("id", requestId)
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("status", status)
                .param("createdAt", dbTime(createdAt))
                .param(
                        "resolvedAt",
                        dbTime(resolvedAt),
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .update();

        return requestId;
    }

    private void insertBlock(
            UUID blockerId,
            UUID blockedId,
            Instant createdAt
    ) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", dbTime(createdAt))
                .update();
    }

    private FriendshipRow friendshipRow(UUID friendshipId) {
        return jdbcClient.sql("""
                SELECT id, user_low_id, user_high_id, created_at,
                       ended_at, ended_by, end_reason
                FROM friendships WHERE id = :friendshipId
                """)
                .param("friendshipId", friendshipId)
                .query((row, rowNumber) -> new FriendshipRow(
                        row.getObject("id", UUID.class),
                        row.getObject("user_low_id", UUID.class),
                        row.getObject("user_high_id", UUID.class),
                        row.getObject("created_at", OffsetDateTime.class)
                                .toInstant(),
                        nullableInstant(row.getObject(
                                "ended_at",
                                OffsetDateTime.class
                        )),
                        row.getObject("ended_by", UUID.class),
                        row.getString("end_reason")
                ))
                .single();
    }

    private RequestRow requestRow(UUID requestId) {
        return jdbcClient.sql("""
                SELECT id, requester_id, recipient_id,
                       status, created_at, resolved_at
                FROM friend_requests WHERE id = :requestId
                """)
                .param("requestId", requestId)
                .query((row, rowNumber) -> new RequestRow(
                        row.getObject("id", UUID.class),
                        row.getObject("requester_id", UUID.class),
                        row.getObject("recipient_id", UUID.class),
                        row.getString("status"),
                        row.getObject("created_at", OffsetDateTime.class)
                                .toInstant(),
                        nullableInstant(row.getObject(
                                "resolved_at",
                                OffsetDateTime.class
                        ))
                ))
                .single();
    }

    private BlockRow blockRow(UUID blockerId, UUID blockedId) {
        return jdbcClient.sql("""
                SELECT blocker_id, blocked_id, created_at
                FROM user_blocks
                WHERE blocker_id = :blockerId AND blocked_id = :blockedId
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .query((row, rowNumber) -> new BlockRow(
                        row.getObject("blocker_id", UUID.class),
                        row.getObject("blocked_id", UUID.class),
                        row.getObject("created_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .single();
    }

    private long friendshipCount(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);

        return jdbcClient.sql("""
                SELECT COUNT(*) FROM friendships
                WHERE user_low_id = :lowId AND user_high_id = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private long activeFriendshipCount(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);

        return jdbcClient.sql("""
                SELECT COUNT(*) FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                  AND ended_at IS NULL
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private long requestCount(UUID firstId, UUID secondId) {
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM friend_requests
                WHERE (requester_id = :firstId AND recipient_id = :secondId)
                   OR (requester_id = :secondId AND recipient_id = :firstId)
                """)
                .param("firstId", firstId)
                .param("secondId", secondId)
                .query(Long.class)
                .single();
    }

    private long blockCount(UUID blockerId, UUID blockedId) {
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM user_blocks
                WHERE blocker_id = :blockerId AND blocked_id = :blockedId
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .query(Long.class)
                .single();
    }

    private DataIntegrityViolationException controlledFailure() {
        return new DataIntegrityViolationException("controlled failure");
    }

    private void assertManagementReason(
            Runnable operation,
            FriendManagementFailureReason expectedReason
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendManagementException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(expectedReason)
                );
    }

    private void assertRequestReason(
            Runnable operation,
            FriendRequestFailureReason expectedReason
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(expectedReason)
                );
    }

    private static Instant nullableInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime dbTime(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private record FriendshipRow(
            UUID id,
            UUID lowId,
            UUID highId,
            Instant createdAt,
            Instant endedAt,
            UUID endedBy,
            String endReason
    ) {
    }

    private record RequestRow(
            UUID id,
            UUID requesterId,
            UUID recipientId,
            String status,
            Instant createdAt,
            Instant resolvedAt
    ) {
    }

    private record BlockRow(
            UUID blockerId,
            UUID blockedId,
            Instant createdAt
    ) {
    }
}
