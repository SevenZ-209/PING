package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.impl.FriendRequestQueriesImpl;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.sql.Types;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.any;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(FriendRequestSendIntegrationTest.ClockConfiguration.class)
class FriendRequestSendIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant NOW = Instant.parse(
            "2026-01-10T00:00:00.123456789Z"
    );

    private static final int WAIT_SECONDS = 10;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock friendRequestTestClock() {
            return new MutableClock(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private FriendRequestService friendRequestService;

    @MockitoSpyBean
    private FriendRequestRepository friendRequestRepository;

    @Autowired
    private FriendRequestQueriesImpl friendRequestQueries;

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
    void send_eligibleUsersPersistsOnePendingRequestOnly() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();

        UUID requestId = friendRequestService.send(actorId, recipientId);

        assertThat(jdbcClient.sql("""
                SELECT requester_id, recipient_id, status,
                       created_at, resolved_at
                FROM friend_requests
                WHERE id = :requestId
                """)
                .param("requestId", requestId)
                .query((row, rowNumber) -> new RequestRow(
                        row.getObject("requester_id", UUID.class),
                        row.getObject("recipient_id", UUID.class),
                        row.getString("status"),
                        row.getObject(
                                "created_at",
                                OffsetDateTime.class
                        ).toInstant(),
                        nullableInstant(row.getObject(
                                "resolved_at",
                                OffsetDateTime.class
                        ))
                ))
                .single()).isEqualTo(new RequestRow(
                        actorId,
                        recipientId,
                        "PENDING",
                        NOW.truncatedTo(java.time.temporal.ChronoUnit.MICROS),
                        null
                ));
        assertThat(friendshipCount(actorId, recipientId)).isZero();
    }

    @Test
    void send_duplicateAndCrossedRequestsAreRejectedWithoutAutoAccept() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();

        UUID firstRequestId = friendRequestService.send(actorId, recipientId);

        assertReason(
                () -> friendRequestService.send(actorId, recipientId),
                FriendRequestFailureReason.PENDING_REQUEST_EXISTS
        );
        assertReason(
                () -> friendRequestService.send(recipientId, actorId),
                FriendRequestFailureReason.PENDING_REQUEST_EXISTS
        );

        assertThat(pendingCount(actorId, recipientId)).isEqualTo(1);
        assertThat(requestExists(firstRequestId)).isTrue();
        assertThat(friendshipCount(actorId, recipientId)).isZero();
    }

    @Test
    void send_requiresVerifiedAndOnboardedActor() {
        UUID unverifiedActor = createUser(false, true);
        UUID recipientId = createEligibleUser();

        assertReason(
                () -> friendRequestService.send(
                        unverifiedActor,
                        recipientId
                ),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        UUID actorWithoutProfile = createUser(true, false);

        assertReason(
                () -> friendRequestService.send(
                        actorWithoutProfile,
                        recipientId
                ),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertThat(totalRequestCount()).isZero();
    }

    @Test
    void send_ineligibleTargetUsesNonLeakingFailure() {
        UUID actorId = createEligibleUser();
        UUID unverifiedTarget = createUser(false, true);
        UUID targetWithoutProfile = createUser(true, false);

        assertReason(
                () -> friendRequestService.send(actorId, unverifiedTarget),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );
        assertReason(
                () -> friendRequestService.send(actorId, targetWithoutProfile),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );
        assertThat(totalRequestCount()).isZero();
    }

    @Test
    void send_blockInEitherDirectionMakesTargetUnavailable() {
        UUID firstActor = createEligibleUser();
        UUID firstTarget = createEligibleUser();
        insertBlock(firstActor, firstTarget);

        assertReason(
                () -> friendRequestService.send(firstActor, firstTarget),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        UUID secondActor = createEligibleUser();
        UUID secondTarget = createEligibleUser();
        insertBlock(secondTarget, secondActor);

        assertReason(
                () -> friendRequestService.send(secondActor, secondTarget),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );
        assertThat(totalRequestCount()).isZero();
    }

    @Test
    void send_activeFriendshipIsRejected() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        insertFriendship(actorId, recipientId, NOW.minus(Duration.ofDays(2)), null);

        assertReason(
                () -> friendRequestService.send(actorId, recipientId),
                FriendRequestFailureReason.ALREADY_FRIENDS
        );
        assertThat(totalRequestCount()).isZero();
    }

    @Test
    void send_declineCooldownIsDirectional() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        Instant declinedAt = NOW.minus(Duration.ofHours(1));
        insertRequest(
                actorId,
                recipientId,
                "DECLINED",
                declinedAt.minusSeconds(1),
                declinedAt
        );

        assertReason(
                () -> friendRequestService.send(actorId, recipientId),
                FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE
        );

        UUID reverseRequestId = friendRequestService.send(
                recipientId,
                actorId
        );

        assertThat(requestExists(reverseRequestId)).isTrue();
        assertThat(pendingCount(actorId, recipientId)).isEqualTo(1);
    }

    @Test
    void send_endedFriendshipSupersedesOlderDeclineCooldown() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        Instant declinedAt = NOW.minus(Duration.ofHours(1));
        insertRequest(
                actorId,
                recipientId,
                "DECLINED",
                declinedAt.minusSeconds(1),
                declinedAt
        );
        insertFriendship(
                actorId,
                recipientId,
                declinedAt,
                declinedAt.plusSeconds(1)
        );

        UUID requestId = friendRequestService.send(actorId, recipientId);

        assertThat(requestExists(requestId)).isTrue();
        assertThat(pendingCount(actorId, recipientId)).isEqualTo(1);
    }

    @Test
    void send_cancelledHistoryDoesNotCreateCooldown() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        Instant cancelledAt = NOW.minusSeconds(30);
        insertRequest(
                actorId,
                recipientId,
                "CANCELLED",
                cancelledAt.minusSeconds(1),
                cancelledAt
        );

        UUID requestId = friendRequestService.send(actorId, recipientId);

        assertThat(requestExists(requestId)).isTrue();
    }

    @Test
    void send_flushFailureRollsBackPendingInsert() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("simulated flush failure");
        doThrow(failure).when(friendRequestRepository).flush();

        assertThatThrownBy(() ->
                friendRequestService.send(actorId, recipientId)
        ).isSameAs(failure);

        assertThat(totalRequestCount()).isZero();
    }

    @Test
    void send_actualPendingPairConstraintConflictIsTranslatedAfterRollback() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();

        doAnswer(invocation -> {
            Object result = friendRequestQueries.findPendingByPair(
                    invocation.getArgument(0)
            );
            insertRequest(
                    recipientId,
                    actorId,
                    "PENDING",
                    NOW.minusSeconds(1),
                    null
            );
            return result;
        }).when(friendRequestRepository).findPendingByPair(any(UserPair.class));

        assertThatThrownBy(() ->
                friendRequestService.send(actorId, recipientId)
        ).isInstanceOfSatisfying(
                FriendRequestException.class,
                exception -> {
                    assertThat(exception.getReason()).isEqualTo(
                            FriendRequestFailureReason.PENDING_REQUEST_EXISTS
                    );
                    PSQLException postgresFailure = findPostgresException(
                            exception
                    );
                    assertThat(postgresFailure.getSQLState()).isEqualTo("23505");
                    assertThat(postgresFailure.getServerErrorMessage())
                            .isNotNull();
                    assertThat(postgresFailure.getServerErrorMessage()
                            .getConstraint()).isEqualTo(
                                    "uq_friend_requests_pending_pair"
                            );
                }
        );

        assertThat(totalRequestCount()).isZero();
    }

    @Test
    void send_concurrentSameDirectionCreatesAtMostOnePendingRequest()
            throws Exception {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();

        List<SendOutcome> outcomes = runConcurrently(
                actorId,
                recipientId,
                actorId,
                recipientId
        );

        assertOneSuccessAndOnePendingFailure(outcomes);
        assertThat(pendingCount(actorId, recipientId)).isEqualTo(1);
        assertThat(friendshipCount(actorId, recipientId)).isZero();
    }

    @Test
    void send_concurrentCrossedRequestsCreateAtMostOnePendingRequest()
            throws Exception {
        UUID firstId = createEligibleUser();
        UUID secondId = createEligibleUser();

        List<SendOutcome> outcomes = runConcurrently(
                firstId,
                secondId,
                secondId,
                firstId
        );

        assertOneSuccessAndOnePendingFailure(outcomes);
        assertThat(pendingCount(firstId, secondId)).isEqualTo(1);
        assertThat(friendshipCount(firstId, secondId)).isZero();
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

    private void insertFriendship(
            UUID firstId,
            UUID secondId,
            Instant createdAt,
            Instant endedAt
    ) {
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
                .param("id", UUID.randomUUID())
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
    }

    private void insertRequest(
            UUID requesterId,
            UUID recipientId,
            String status,
            Instant createdAt,
            Instant resolvedAt
    ) {
        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id,
                    status, created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId,
                    :status, :createdAt, :resolvedAt
                )
                """)
                .param("id", UUID.randomUUID())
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
    }

    private List<SendOutcome> runConcurrently(
            UUID firstActor,
            UUID firstRecipient,
            UUID secondActor,
            UUID secondRecipient
    ) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Future<SendOutcome> first = executor.submit(() -> sendWhenReleased(
                ready,
                start,
                firstActor,
                firstRecipient
        ));
        Future<SendOutcome> second = executor.submit(() -> sendWhenReleased(
                ready,
                start,
                secondActor,
                secondRecipient
        ));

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

    private SendOutcome sendWhenReleased(
            CountDownLatch ready,
            CountDownLatch start,
            UUID actorId,
            UUID recipientId
    ) {
        ready.countDown();
        await(start);

        try {
            return new SendOutcome(
                    friendRequestService.send(actorId, recipientId),
                    null
            );
        } catch (FriendRequestException exception) {
            return new SendOutcome(null, exception.getReason());
        }
    }

    private void assertOneSuccessAndOnePendingFailure(
            List<SendOutcome> outcomes
    ) {
        assertThat(outcomes).filteredOn(outcome -> outcome.requestId() != null)
                .hasSize(1);
        assertThat(outcomes).filteredOn(outcome -> outcome.reason()
                        == FriendRequestFailureReason.PENDING_REQUEST_EXISTS)
                .hasSize(1);
    }

    private long pendingCount(UUID firstId, UUID secondId) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friend_requests
                WHERE status = 'PENDING'
                  AND (
                    (requester_id = :firstId AND recipient_id = :secondId)
                    OR
                    (requester_id = :secondId AND recipient_id = :firstId)
                  )
                """)
                .param("firstId", firstId)
                .param("secondId", secondId)
                .query(Long.class)
                .single();
    }

    private long friendshipCount(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);

        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private long totalRequestCount() {
        return jdbcClient.sql("SELECT COUNT(*) FROM friend_requests")
                .query(Long.class)
                .single();
    }

    private boolean requestExists(UUID requestId) {
        return Boolean.TRUE.equals(jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM friend_requests WHERE id = :requestId
                )
                """)
                .param("requestId", requestId)
                .query(Boolean.class)
                .single());
    }

    private static Instant nullableInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime dbTime(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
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

    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for test coordination");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Test coordination was interrupted", exception);
        }
    }

    private SendOutcome await(Future<SendOutcome> future) throws Exception {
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

    private record RequestRow(
            UUID requesterId,
            UUID recipientId,
            String status,
            Instant createdAt,
            Instant resolvedAt
    ) {
    }

    private record SendOutcome(
            UUID requestId,
            FriendRequestFailureReason reason
    ) {
    }
}
