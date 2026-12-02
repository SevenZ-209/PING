package com.ping.backend.service;

import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.impl.FriendshipCommandsImpl;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
@Import(FriendRequestAcceptIntegrationTest.ClockConfiguration.class)
class FriendRequestAcceptIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant NOW = Instant.parse(
            "2026-01-11T00:00:00.123456789Z"
    );

    private static final Instant DB_NOW = NOW.truncatedTo(
            java.time.temporal.ChronoUnit.MICROS
    );

    private static final int WAIT_SECONDS = 10;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock friendRequestAcceptTestClock() {
            return new MutableClock(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private FriendRequestService friendRequestService;

    @Autowired
    private FriendRequestRepository friendRequestRepository;

    @MockitoSpyBean
    private FriendshipRepository friendshipRepository;

    @Autowired
    private FriendshipCommandsImpl friendshipCommands;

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
    void accept_successTransitionsRequestAndCreatesActiveFriendship() {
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

        RequestRow request = requestRow(requestId);
        FriendshipRow friendship = friendshipRow(friendshipId);
        UserPair pair = UserPair.of(requesterId, recipientId);

        assertThat(request.status()).isEqualTo("ACCEPTED");
        assertThat(request.resolvedAt()).isEqualTo(DB_NOW);
        assertThat(friendship.lowId()).isEqualTo(pair.lowId());
        assertThat(friendship.highId()).isEqualTo(pair.highId());
        assertThat(friendship.createdAt()).isEqualTo(DB_NOW);
        assertThat(friendship.endedAt()).isNull();
        assertThat(friendship.createdAt()).isEqualTo(request.resolvedAt());
        assertThat(activeFriendshipCount(requesterId, recipientId))
                .isEqualTo(1);
    }

    @Test
    void accept_requesterUnrelatedAndMissingRequestAreNotAccessible() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID unrelatedId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );

        assertReason(
                () -> friendRequestService.accept(requesterId, requestId),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> friendRequestService.accept(unrelatedId, requestId),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> friendRequestService.accept(
                        recipientId,
                        UUID.randomUUID()
                ),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        assertThat(requestRow(requestId).status()).isEqualTo("PENDING");
        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void accept_repeatedAttemptIsStrictAndPreservesOriginalTimestamps() {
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
        RequestRow accepted = requestRow(requestId);
        FriendshipRow friendship = friendshipRow(friendshipId);

        clock.setInstant(NOW.plus(Duration.ofHours(1)));
        assertReason(
                () -> friendRequestService.accept(recipientId, requestId),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );

        assertThat(requestRow(requestId)).isEqualTo(accepted);
        assertThat(friendshipRow(friendshipId)).isEqualTo(friendship);
        assertThat(friendshipCount(requesterId, recipientId)).isEqualTo(1);
    }

    @Test
    void accept_cancelledDeclinedAndBlockedRequestsAreNotPending() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();

        for (String status : List.of("CANCELLED", "DECLINED", "BLOCKED")) {
            UUID requestId = insertRequest(
                    requesterId,
                    recipientId,
                    status,
                    NOW.minusSeconds(20),
                    NOW.minusSeconds(10)
            );

            assertReason(
                    () -> friendRequestService.accept(
                            recipientId,
                            requestId
                    ),
                    FriendRequestFailureReason.REQUEST_NOT_PENDING
            );
        }

        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void accept_revalidatesActorAndRequesterEligibility() {
        UUID firstRequester = createEligibleUser();
        UUID firstRecipient = createEligibleUser();
        UUID firstRequest = friendRequestService.send(
                firstRequester,
                firstRecipient
        );
        removeProfile(firstRecipient);

        assertReason(
                () -> friendRequestService.accept(
                        firstRecipient,
                        firstRequest
                ),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        UUID secondRequester = createEligibleUser();
        UUID secondRecipient = createEligibleUser();
        UUID secondRequest = friendRequestService.send(
                secondRequester,
                secondRecipient
        );
        removeProfile(secondRequester);

        assertReason(
                () -> friendRequestService.accept(
                        secondRecipient,
                        secondRequest
                ),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        assertThat(requestRow(firstRequest).status()).isEqualTo("PENDING");
        assertThat(requestRow(secondRequest).status()).isEqualTo("PENDING");
    }

    @Test
    void accept_bilateralBlockPreventsMutation() {
        UUID firstRequester = createEligibleUser();
        UUID firstRecipient = createEligibleUser();
        UUID firstRequest = friendRequestService.send(
                firstRequester,
                firstRecipient
        );
        insertBlock(firstRecipient, firstRequester);

        assertReason(
                () -> friendRequestService.accept(
                        firstRecipient,
                        firstRequest
                ),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        UUID secondRequester = createEligibleUser();
        UUID secondRecipient = createEligibleUser();
        UUID secondRequest = friendRequestService.send(
                secondRequester,
                secondRecipient
        );
        insertBlock(secondRequester, secondRecipient);

        assertReason(
                () -> friendRequestService.accept(
                        secondRecipient,
                        secondRequest
                ),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        assertThat(requestRow(firstRequest).status()).isEqualTo("PENDING");
        assertThat(requestRow(secondRequest).status()).isEqualTo("PENDING");
        assertThat(friendshipCount(firstRequester, firstRecipient)).isZero();
        assertThat(friendshipCount(secondRequester, secondRecipient)).isZero();
    }

    @Test
    void accept_activeFriendshipPreventsMutation() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        insertFriendship(
                requesterId,
                recipientId,
                NOW.minusSeconds(1),
                null
        );

        assertReason(
                () -> friendRequestService.accept(recipientId, requestId),
                FriendRequestFailureReason.ALREADY_FRIENDS
        );

        assertThat(requestRow(requestId).status()).isEqualTo("PENDING");
        assertThat(activeFriendshipCount(requesterId, recipientId))
                .isEqualTo(1);
    }

    @Test
    void accept_ignoresDeclineCooldownHistory() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        insertRequest(
                requesterId,
                recipientId,
                "DECLINED",
                NOW.minus(Duration.ofHours(2)),
                NOW.minus(Duration.ofHours(1))
        );
        UUID pendingId = insertRequest(
                requesterId,
                recipientId,
                "PENDING",
                NOW.minusSeconds(10),
                null
        );

        UUID friendshipId = friendRequestService.accept(
                recipientId,
                pendingId
        );

        assertThat(requestRow(pendingId).status()).isEqualTo("ACCEPTED");
        assertThat(friendshipRow(friendshipId).createdAt()).isEqualTo(DB_NOW);
    }

    @Test
    void accept_preservesEndedHistoryAndCreatesNewLifecycle() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID endedId = insertFriendship(
                requesterId,
                recipientId,
                NOW.minus(Duration.ofDays(2)),
                NOW.minus(Duration.ofDays(1))
        );
        FriendshipRow endedBefore = friendshipRow(endedId);
        UUID requestId = insertRequest(
                requesterId,
                recipientId,
                "PENDING",
                NOW.minusSeconds(10),
                null
        );

        UUID activeId = friendRequestService.accept(
                recipientId,
                requestId
        );

        assertThat(friendshipRow(endedId)).isEqualTo(endedBefore);
        assertThat(friendshipRow(activeId).endedAt()).isNull();
        assertThat(friendshipCount(requesterId, recipientId)).isEqualTo(2);
        assertThat(activeFriendshipCount(requesterId, recipientId))
                .isEqualTo(1);
    }

    @Test
    void accept_actualActivePairConflictRollsBackFlushedRequestUpdate() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        AtomicBoolean acceptedUpdateReachedDatabase = new AtomicBoolean();

        doAnswer(invocation -> {
            friendRequestRepository.flush();
            acceptedUpdateReachedDatabase.set(
                    "ACCEPTED".equals(requestRow(requestId).status())
            );
            insertFriendship(
                    requesterId,
                    recipientId,
                    NOW.minusSeconds(1),
                    null
            );
            friendshipCommands.persist(invocation.getArgument(0));
            return null;
        }).when(friendshipRepository).persist(any(Friendship.class));

        assertThatThrownBy(() ->
                friendRequestService.accept(recipientId, requestId)
        ).isInstanceOfSatisfying(
                FriendRequestException.class,
                exception -> {
                    assertThat(exception.getReason()).isEqualTo(
                            FriendRequestFailureReason.ALREADY_FRIENDS
                    );
                    PSQLException postgresFailure = findPostgresException(
                            exception
                    );
                    assertThat(postgresFailure.getSQLState())
                            .isEqualTo("23505");
                    assertThat(postgresFailure.getServerErrorMessage())
                            .isNotNull();
                    assertThat(postgresFailure.getServerErrorMessage()
                            .getConstraint()).isEqualTo(
                                    "uq_friendships_active_pair"
                            );
                }
        );

        assertThat(acceptedUpdateReachedDatabase).isTrue();
        assertThat(requestRow(requestId)).satisfies(row -> {
            assertThat(row.status()).isEqualTo("PENDING");
            assertThat(row.resolvedAt()).isNull();
        });
        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void accept_twoConcurrentAttemptsCreateOneFriendship() throws Exception {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );

        List<AcceptOutcome> outcomes = runConcurrently(
                recipientId,
                requestId
        );

        assertThat(outcomes)
                .filteredOn(outcome -> outcome.friendshipId() != null)
                .hasSize(1);
        assertThat(outcomes)
                .filteredOn(outcome -> outcome.reason()
                        == FriendRequestFailureReason.REQUEST_NOT_PENDING)
                .hasSize(1);
        assertThat(requestRow(requestId).status()).isEqualTo("ACCEPTED");
        assertThat(friendshipCount(requesterId, recipientId)).isEqualTo(1);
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

    private void removeProfile(UUID userId) {
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :userId")
                .param("userId", userId)
                .update();
    }

    private void insertBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", dbTime(NOW.minusSeconds(1)))
                .update();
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

    private UUID insertFriendship(
            UUID firstId,
            UUID secondId,
            Instant createdAt,
            Instant endedAt
    ) {
        UUID friendshipId = UUID.randomUUID();
        UserPair pair = UserPair.of(firstId, secondId);

        jdbcClient.sql("""
                INSERT INTO friendships (
                    id, user_low_id, user_high_id, created_at,
                    ended_at, ended_by, end_reason
                ) VALUES (
                    :id, :lowId, :highId, :createdAt,
                    :endedAt, :endedBy, :endReason
                )
                """)
                .param("id", friendshipId)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .param("createdAt", dbTime(createdAt))
                .param(
                        "endedAt",
                        dbTime(endedAt),
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .param("endedBy", endedAt == null ? null : firstId)
                .param("endReason", endedAt == null ? null : "UNFRIENDED")
                .update();

        return friendshipId;
    }

    private RequestRow requestRow(UUID requestId) {
        return jdbcClient.sql("""
                SELECT status, created_at, resolved_at
                FROM friend_requests
                WHERE id = :requestId
                """)
                .param("requestId", requestId)
                .query((row, rowNumber) -> new RequestRow(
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

    private FriendshipRow friendshipRow(UUID friendshipId) {
        return jdbcClient.sql("""
                SELECT user_low_id, user_high_id, created_at, ended_at
                FROM friendships
                WHERE id = :friendshipId
                """)
                .param("friendshipId", friendshipId)
                .query((row, rowNumber) -> new FriendshipRow(
                        row.getObject("user_low_id", UUID.class),
                        row.getObject("user_high_id", UUID.class),
                        row.getObject("created_at", OffsetDateTime.class)
                                .toInstant(),
                        nullableInstant(row.getObject(
                                "ended_at",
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

    private List<AcceptOutcome> runConcurrently(
            UUID actorId,
            UUID requestId
    ) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<AcceptOutcome> first = executor.submit(() ->
                acceptWhenReleased(ready, start, actorId, requestId)
        );
        Future<AcceptOutcome> second = executor.submit(() ->
                acceptWhenReleased(ready, start, actorId, requestId)
        );

        try {
            await(ready);
            start.countDown();
            return List.of(await(first), await(second));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(
                    WAIT_SECONDS,
                    TimeUnit.SECONDS
            )).isTrue();
        }
    }

    private AcceptOutcome acceptWhenReleased(
            CountDownLatch ready,
            CountDownLatch start,
            UUID actorId,
            UUID requestId
    ) {
        ready.countDown();
        await(start);

        try {
            return new AcceptOutcome(
                    friendRequestService.accept(actorId, requestId),
                    null
            );
        } catch (FriendRequestException exception) {
            return new AcceptOutcome(null, exception.getReason());
        }
    }

    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for coordination");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Coordination interrupted", exception);
        }
    }

    private AcceptOutcome await(Future<AcceptOutcome> future)
            throws Exception {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof Exception workerFailure) {
                throw workerFailure;
            }
            throw new AssertionError("Unexpected worker failure", cause);
        } catch (TimeoutException exception) {
            throw new AssertionError("Timed out waiting for worker", exception);
        }
    }

    private PSQLException findPostgresException(Throwable failure) {
        Throwable current = failure;

        while (current != null) {
            if (current instanceof PSQLException postgresException) {
                return postgresException;
            }
            current = current.getCause();
        }

        throw new AssertionError("Expected PostgreSQL failure", failure);
    }

    private void assertReason(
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

    private record RequestRow(
            String status,
            Instant createdAt,
            Instant resolvedAt
    ) {
    }

    private record FriendshipRow(
            UUID lowId,
            UUID highId,
            Instant createdAt,
            Instant endedAt
    ) {
    }

    private record AcceptOutcome(
            UUID friendshipId,
            FriendRequestFailureReason reason
    ) {
    }
}
