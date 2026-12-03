package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.repository.FriendshipRepository;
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
@Import(FriendManagementUnfriendIntegrationTest.ClockConfiguration.class)
class FriendManagementUnfriendIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant NOW = Instant.parse(
            "2026-02-01T00:00:00.123456789Z"
    );

    private static final Instant DB_NOW = NOW.truncatedTo(ChronoUnit.MICROS);

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock friendManagementTestClock() {
            return new MutableClock(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private FriendManagementService friendManagementService;

    @Autowired
    private FriendRequestService friendRequestService;

    @MockitoSpyBean
    private FriendshipRepository friendshipRepository;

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
    void unfriend_realAcceptedFriendshipPreservesLifecycleAndRequest() {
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
        RequestRow requestBefore = requestRow(requestId);
        FriendshipRow friendshipBefore = friendshipRow(friendshipId);
        Instant endedAt = DB_NOW.plusSeconds(30);
        clock.setInstant(endedAt.plusNanos(999));

        friendManagementService.unfriend(requesterId, recipientId);

        FriendshipRow friendshipAfter = friendshipRow(friendshipId);
        assertThat(friendshipAfter.id()).isEqualTo(friendshipBefore.id());
        assertThat(friendshipAfter.lowId()).isEqualTo(friendshipBefore.lowId());
        assertThat(friendshipAfter.highId())
                .isEqualTo(friendshipBefore.highId());
        assertThat(friendshipAfter.createdAt())
                .isEqualTo(friendshipBefore.createdAt());
        assertThat(friendshipAfter.endedAt()).isEqualTo(endedAt);
        assertThat(friendshipAfter.endedBy()).isEqualTo(requesterId);
        assertThat(friendshipAfter.endReason()).isEqualTo("UNFRIENDED");
        assertThat(requestRow(requestId)).isEqualTo(requestBefore);
        assertThat(activeFriendshipCount(requesterId, recipientId)).isZero();
        assertThat(friendshipCount(requesterId, recipientId)).isEqualTo(1);
    }

    @Test
    void unfriend_recipientCanEndFriendship() {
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

        friendManagementService.unfriend(recipientId, requesterId);

        FriendshipRow row = friendshipRow(friendshipId);
        assertThat(row.endedAt()).isEqualTo(DB_NOW);
        assertThat(row.endedBy()).isEqualTo(recipientId);
        assertThat(row.endReason()).isEqualTo("UNFRIENDED");
    }

    @Test
    void unfriend_repeatedCallPreservesOriginalTermination() {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();
        UUID friendshipId = insertFriendship(
                firstId,
                secondId,
                DB_NOW.minusSeconds(60)
        );

        friendManagementService.unfriend(firstId, secondId);
        FriendshipRow ended = friendshipRow(friendshipId);
        clock.setInstant(DB_NOW.plusSeconds(60));

        friendManagementService.unfriend(secondId, firstId);

        assertThat(friendshipRow(friendshipId)).isEqualTo(ended);
    }

    @Test
    void unfriend_existingTargetWithoutActiveFriendshipIsSuccessful() {
        UUID actorId = createEligibleUser();
        UUID targetId = createEligibleUser();

        friendManagementService.unfriend(actorId, targetId);

        assertThat(friendshipCount(actorId, targetId)).isZero();
    }

    @Test
    void unfriend_missingTargetWithoutActiveFriendshipIsSuccessful() {
        UUID actorId = createEligibleUser();
        UUID missingTargetId = UUID.randomUUID();

        friendManagementService.unfriend(actorId, missingTargetId);

        assertThat(friendshipCount(actorId, missingTargetId)).isZero();
    }

    @Test
    void unfriend_missingActorFailsWithoutMutation() {
        UUID missingActorId = UUID.randomUUID();
        UUID targetId = createEligibleUser();

        assertReason(
                () -> friendManagementService.unfriend(
                        missingActorId,
                        targetId
                ),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );

        assertThat(friendshipCount(missingActorId, targetId)).isZero();
    }

    @Test
    void unfriend_unverifiedExistingActorCanEndFriendship() {
        UUID actorId = createEligibleUser();
        UUID otherId = createEligibleUser();
        UUID friendshipId = insertFriendship(
                actorId,
                otherId,
                DB_NOW.minusSeconds(60)
        );
        markUnverified(actorId);

        friendManagementService.unfriend(actorId, otherId);

        assertThat(friendshipRow(friendshipId).endedBy()).isEqualTo(actorId);
    }

    @Test
    void unfriend_nonOnboardedExistingActorCanEndFriendship() {
        UUID actorId = createEligibleUser();
        UUID otherId = createEligibleUser();
        UUID friendshipId = insertFriendship(
                actorId,
                otherId,
                DB_NOW.minusSeconds(60)
        );
        removeProfile(actorId);

        friendManagementService.unfriend(actorId, otherId);

        assertThat(friendshipRow(friendshipId).endedBy()).isEqualTo(actorId);
    }

    @Test
    void unfriend_allowsNewLifecycleAndSupersedesDeclineCooldown() {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();
        Instant declinedAt = DB_NOW.minus(Duration.ofHours(1));
        UUID declinedRequestId = insertRequest(
                firstId,
                secondId,
                "DECLINED",
                declinedAt.minusSeconds(1),
                declinedAt
        );
        UUID originalFriendshipId = insertFriendship(
                firstId,
                secondId,
                declinedAt
        );

        friendManagementService.unfriend(firstId, secondId);
        FriendshipRow originalEnded = friendshipRow(originalFriendshipId);
        RequestRow declineHistory = requestRow(declinedRequestId);
        clock.setInstant(DB_NOW.plusSeconds(1));

        UUID newRequestId = friendRequestService.send(firstId, secondId);
        UUID newFriendshipId = friendRequestService.accept(
                secondId,
                newRequestId
        );

        assertThat(friendshipRow(originalFriendshipId))
                .isEqualTo(originalEnded);
        assertThat(friendshipRow(originalFriendshipId).endedAt()).isNotNull();
        assertThat(friendshipRow(newFriendshipId).endedAt()).isNull();
        assertThat(newFriendshipId).isNotEqualTo(originalFriendshipId);
        assertThat(friendshipCount(firstId, secondId)).isEqualTo(2);
        assertThat(activeFriendshipCount(firstId, secondId)).isEqualTo(1);
        assertThat(requestRow(declinedRequestId)).isEqualTo(declineHistory);
        assertThat(requestRow(newRequestId).status()).isEqualTo("ACCEPTED");
    }

    @Test
    void unfriend_failureAfterFlushedUpdateRollsBackActiveState() {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();
        UUID friendshipId = insertFriendship(
                firstId,
                secondId,
                DB_NOW.minusSeconds(60)
        );
        AtomicBoolean endedUpdateReachedDatabase = new AtomicBoolean();
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("controlled failure");

        doAnswer(invocation -> {
            entityManager.flush();
            FriendshipRow inTransaction = friendshipRow(friendshipId);
            endedUpdateReachedDatabase.set(
                    inTransaction.endedAt() != null
                            && firstId.equals(inTransaction.endedBy())
                            && "UNFRIENDED".equals(
                                    inTransaction.endReason()
                            )
            );
            throw failure;
        }).when(friendshipRepository).flush();

        assertThatThrownBy(() ->
                friendManagementService.unfriend(firstId, secondId)
        ).isSameAs(failure);

        assertThat(endedUpdateReachedDatabase).isTrue();
        FriendshipRow afterRollback = friendshipRow(friendshipId);
        assertThat(afterRollback.endedAt()).isNull();
        assertThat(afterRollback.endedBy()).isNull();
        assertThat(afterRollback.endReason()).isNull();
        assertThat(activeFriendshipCount(firstId, secondId)).isEqualTo(1);
    }

    private UUID createEligibleUser() {
        UUID userId = UUID.randomUUID();
        Instant createdAt = NOW.minus(Duration.ofDays(10));

        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    created_at, updated_at, email_verified_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :createdAt, :createdAt, :createdAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", "Test User")
                .param("createdAt", dbTime(createdAt))
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username)
                VALUES (:userId, :username)
                """)
                .param("userId", userId)
                .param("username", "u" + userId.toString()
                        .replace("-", "").substring(0, 20))
                .update();

        createdUserIds.add(userId);
        return userId;
    }

    private void markUnverified(UUID userId) {
        jdbcClient.sql("""
                UPDATE users SET email_verified_at = NULL WHERE id = :userId
                """)
                .param("userId", userId)
                .update();
    }

    private void removeProfile(UUID userId) {
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :userId")
                .param("userId", userId)
                .update();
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

    private FriendshipRow friendshipRow(UUID friendshipId) {
        return jdbcClient.sql("""
                SELECT id, user_low_id, user_high_id, created_at,
                       ended_at, ended_by, end_reason
                FROM friendships
                WHERE id = :friendshipId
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
                FROM friend_requests
                WHERE id = :requestId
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

    private void assertReason(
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
}
