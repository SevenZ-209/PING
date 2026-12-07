package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=8",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import({
        FriendRequestConcurrencyIntegrationTest.ClockConfiguration.class,
        FriendRequestConcurrencyIntegrationTest.LockConfiguration.class
})
@Execution(ExecutionMode.SAME_THREAD)
class FriendRequestConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-05-01T10:15:30.123456Z");

    private static final Instant CREATED_AT =
            INITIAL_TIME.minus(Duration.ofHours(2));

    private static final int WAIT_SECONDS = 15;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock friendRequestConcurrencyClock() {
            return new MutableClock(INITIAL_TIME, ZoneOffset.UTC);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LockConfiguration {

        @Bean
        @Primary
        CoordinatingRelationshipAdvisoryLock coordinatingRelationshipLock(
                @Qualifier("postgresRelationshipAdvisoryLock")
                RelationshipAdvisoryLock delegate,
                JdbcClient jdbcClient
        ) {
            return new CoordinatingRelationshipAdvisoryLock(
                    delegate,
                    jdbcClient
            );
        }
    }

    @Autowired
    private FriendRequestService service;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock clock;

    @Autowired
    private CoordinatingRelationshipAdvisoryLock coordinatingLock;

    @Autowired
    @Qualifier("postgresRelationshipAdvisoryLock")
    private RelationshipAdvisoryLock productionLock;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<UUID> createdUserIds = new ArrayList<>();

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        clock.setInstant(INITIAL_TIME);
        coordinatingLock.clearPlan();
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        coordinatingLock.releaseAll();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS))
                .isTrue();
        coordinatingLock.clearPlan();

        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void sameDirectionConcurrentSend_waiterObservesCommittedRequest() {
        verifyConcurrentSend(false);
    }

    @Test
    void crossedConcurrentSend_waiterObservesCommittedRequest() {
        verifyConcurrentSend(true);
    }

    @Test
    void concurrentAccept_onlyFirstTransitionCreatesFriendship() {
        verifyTerminalRace(Operation.ACCEPT, Operation.ACCEPT);
    }

    @ParameterizedTest(name = "{0} wins before {1}")
    @MethodSource("competingTerminalOrders")
    void competingTerminalOperations_onlyWinnerCommits(
            Operation winner,
            Operation loser
    ) {
        verifyTerminalRace(winner, loser);
    }

    private static Stream<Arguments> competingTerminalOrders() {
        return Stream.of(
                Arguments.of(Operation.ACCEPT, Operation.DECLINE),
                Arguments.of(Operation.DECLINE, Operation.ACCEPT),
                Arguments.of(Operation.ACCEPT, Operation.CANCEL),
                Arguments.of(Operation.CANCEL, Operation.ACCEPT),
                Arguments.of(Operation.DECLINE, Operation.CANCEL),
                Arguments.of(Operation.CANCEL, Operation.DECLINE)
        );
    }

    @Test
    void waitingResolution_usesPostLockApplicationTime() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = insertPendingRequest(requesterId, recipientId);
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 2);

        Future<Outcome> holder = submit(() -> capture(() -> {
            service.send(recipientId, requesterId);
            return null;
        }));
        awaitAcquired(plan.gate(0));

        Future<Outcome> waiter = submit(() -> capture(() -> {
            service.decline(recipientId, requestId);
            return null;
        }));
        assertBlocked(plan, holder, waiter);

        plan.gate(0).release();
        assertFailure(
                await(holder),
                FriendRequestFailureReason.PENDING_REQUEST_EXISTS
        );
        awaitAcquired(plan.gate(1));

        Instant postLockTime = INITIAL_TIME
                .plus(Duration.ofHours(3))
                .plusNanos(789);
        clock.setInstant(postLockTime);
        plan.gate(1).release();

        assertThat(await(waiter).successful()).isTrue();
        RequestRow row = requestRow(requestId);
        assertThat(row.status()).isEqualTo("DECLINED");
        assertThat(row.resolvedAt()).isEqualTo(
                postLockTime.truncatedTo(ChronoUnit.MICROS)
        );
        assertImmutable(row, requestId, requesterId, recipientId);
        assertFriendshipState(pair, 0, 0);
    }

    @Test
    void cancellationThenWaitingResend_createsNewPendingRequest() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID originalRequestId = insertPendingRequest(
                requesterId,
                recipientId
        );
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 2);

        Future<Outcome> holder = submit(() -> capture(() -> {
            service.cancel(requesterId, originalRequestId);
            return null;
        }));
        awaitAcquired(plan.gate(0));

        Future<Outcome> waiter = submit(() -> capture(
                () -> service.send(requesterId, recipientId)
        ));
        assertBlocked(plan, holder, waiter);

        plan.gate(0).release();
        assertThat(await(holder).successful()).isTrue();
        awaitAcquired(plan.gate(1));

        Instant resendTime = INITIAL_TIME.plus(Duration.ofMinutes(20));
        clock.setInstant(resendTime);
        plan.gate(1).release();

        Outcome resend = await(waiter);
        assertThat(resend.successful()).isTrue();
        UUID newRequestId = resend.value();
        assertThat(newRequestId).isNotEqualTo(originalRequestId);

        RequestRow cancelled = requestRow(originalRequestId);
        assertThat(cancelled.status()).isEqualTo("CANCELLED");
        assertThat(cancelled.resolvedAt()).isEqualTo(INITIAL_TIME);
        assertImmutable(
                cancelled,
                originalRequestId,
                requesterId,
                recipientId
        );

        RequestRow pending = requestRow(newRequestId);
        assertThat(pending.id()).isEqualTo(newRequestId);
        assertThat(pending.requesterId()).isEqualTo(requesterId);
        assertThat(pending.recipientId()).isEqualTo(recipientId);
        assertThat(pending.status()).isEqualTo("PENDING");
        assertThat(pending.createdAt()).isEqualTo(resendTime);
        assertThat(pending.resolvedAt()).isNull();
        assertThat(requestCount(pair)).isEqualTo(2);
        assertFriendshipState(pair, 0, 0);
    }

    @Test
    void declineThenWaitingResend_evaluatesCooldownAfterLock() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = insertPendingRequest(requesterId, recipientId);
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 2);

        Future<Outcome> holder = submit(() -> capture(() -> {
            service.decline(recipientId, requestId);
            return null;
        }));
        awaitAcquired(plan.gate(0));

        Future<Outcome> waiter = submit(() -> capture(
                () -> service.send(requesterId, recipientId)
        ));
        assertBlocked(plan, holder, waiter);

        plan.gate(0).release();
        assertThat(await(holder).successful()).isTrue();
        awaitAcquired(plan.gate(1));

        Instant waitingSendTime = INITIAL_TIME.plus(Duration.ofHours(23));
        clock.setInstant(waitingSendTime);
        plan.gate(1).release();

        assertFailure(
                await(waiter),
                FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE
        );
        RequestRow row = requestRow(requestId);
        assertThat(row.status()).isEqualTo("DECLINED");
        assertThat(row.resolvedAt()).isEqualTo(INITIAL_TIME);
        assertImmutable(row, requestId, requesterId, recipientId);
        assertThat(requestCount(pair)).isEqualTo(1);
        assertFriendshipState(pair, 0, 0);
    }

    @Test
    void waitingSend_crossesCooldownBoundaryAfterLockAcquisition() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        Instant declinedAt = INITIAL_TIME.minus(Duration.ofHours(1));
        Instant boundary = declinedAt.plus(Duration.ofHours(24));
        UUID declinedRequestId = insertDeclinedRequest(
                requesterId,
                recipientId,
                declinedAt
        );
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 1);
        IndependentLockGate holderGate = new IndependentLockGate();

        clock.setInstant(boundary.minus(1, ChronoUnit.MICROS));
        Future<Void> holder = holdIndependentLock(pair, holderGate);
        awaitLatch(holderGate.acquired(), "independent lock acquisition");
        assertThat(holderGate.backendPid()).isPositive();

        Future<Outcome> waiter = submit(() -> capture(
                () -> service.send(requesterId, recipientId)
        ));
        AcquisitionGate waitingGate = plan.gate(0);
        awaitEntered(waitingGate);
        awaitDatabaseBlocking(
                waitingGate.backendPid(),
                holderGate.backendPid()
        );
        assertThat(waitingGate.acquired()).isFalse();
        assertThat(waiter.isDone()).isFalse();

        holderGate.release();
        await(holder);
        awaitAcquired(waitingGate);

        clock.setInstant(boundary);
        waitingGate.release();

        Outcome outcome = await(waiter);
        assertThat(outcome.successful()).isTrue();
        UUID newRequestId = outcome.value();

        RequestRow declineHistory = requestRow(declinedRequestId);
        assertThat(declineHistory.status()).isEqualTo("DECLINED");
        assertThat(declineHistory.resolvedAt()).isEqualTo(declinedAt);
        assertImmutable(
                declineHistory,
                declinedRequestId,
                requesterId,
                recipientId
        );

        RequestRow pending = requestRow(newRequestId);
        assertThat(pending.id()).isEqualTo(newRequestId);
        assertThat(pending.requesterId()).isEqualTo(requesterId);
        assertThat(pending.recipientId()).isEqualTo(recipientId);
        assertThat(pending.status()).isEqualTo("PENDING");
        assertThat(pending.createdAt()).isEqualTo(boundary);
        assertThat(pending.resolvedAt()).isNull();
        assertThat(requestCount(pair)).isEqualTo(2);
        assertThat(pendingRequestCount(pair)).isEqualTo(1);
        assertFriendshipState(pair, 0, 0);
    }

    @Test
    void unauthorizedRequestMutations_doNotWaitForHeldRelationshipLock() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID unrelatedId = createEligibleUser();
        UUID requestId = insertPendingRequest(requesterId, recipientId);
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 1);
        IndependentLockGate holderGate = new IndependentLockGate();

        Future<Void> holder = holdIndependentLock(pair, holderGate);
        try {
            awaitLatch(holderGate.acquired(), "independent lock acquisition");

            assertFailure(
                    capture(() -> service.accept(requesterId, requestId)),
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );
            assertFailure(
                    capture(() -> service.accept(unrelatedId, requestId)),
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );
            assertFailure(
                    capture(() -> {
                        service.decline(requesterId, requestId);
                        return null;
                    }),
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );
            assertFailure(
                    capture(() -> {
                        service.cancel(recipientId, requestId);
                        return null;
                    }),
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );
            assertFailure(
                    capture(() -> service.accept(
                            recipientId,
                            UUID.randomUUID()
                    )),
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );

            assertThat(holder.isDone()).isFalse();
            assertThat(plan.gate(0).entered().getCount()).isEqualTo(1);
            assertThat(requestRow(requestId).status()).isEqualTo("PENDING");
            assertFriendshipState(pair, 0, 0);
        } finally {
            holderGate.release();
            await(holder);
        }
    }

    @Test
    void ineligibleSendActors_doNotWaitForHeldRelationshipLock() {
        UUID recipientId = createEligibleUser();
        UUID unverifiedId = createUser(false, true);
        UUID profilelessId = createUser(true, false);
        UUID missingId = UUID.randomUUID();

        for (UUID ineligibleActorId : List.of(
                unverifiedId,
                profilelessId,
                missingId
        )) {
            UserPair pair = UserPair.of(ineligibleActorId, recipientId);
            LockPlan plan = coordinatingLock.plan(pair, 1);
            IndependentLockGate holderGate = new IndependentLockGate();

            Future<Void> holder = holdIndependentLock(pair, holderGate);
            try {
                awaitLatch(
                        holderGate.acquired(),
                        "independent lock acquisition"
                );

                assertFailure(
                        capture(() -> service.send(
                                ineligibleActorId,
                                recipientId
                        )),
                        FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
                );

                assertThat(holder.isDone()).isFalse();
                assertThat(plan.gate(0).entered().getCount()).isEqualTo(1);
                assertThat(requestCount(pair)).isZero();
            } finally {
                holderGate.release();
                await(holder);
                coordinatingLock.clearPlan();
            }
        }
    }

    @Test
    void authorizedAccept_respectsLockContentionAndFreshPostLockDeletion() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = insertPendingRequest(requesterId, recipientId);
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 2);
        IndependentLockGate holderGate = new IndependentLockGate();

        Future<Void> holder = holdIndependentLock(pair, holderGate);
        try {
            awaitLatch(holderGate.acquired(), "independent lock acquisition");

            Future<Outcome> timedOutWaiter = submit(() -> capture(
                    () -> service.accept(recipientId, requestId)
            ));
            awaitEntered(plan.gate(0));
            awaitDatabaseBlocking(
                    plan.gate(0).backendPid(),
                    holderGate.backendPid()
            );

            Outcome timedOut = await(timedOutWaiter);
            assertThat(timedOut.failure())
                    .isInstanceOf(RelationshipLockContentionException.class);
            assertThat(holder.isDone()).isFalse();
        } finally {
            holderGate.release();
            await(holder);
        }

        LockPlan deletePlan = new LockPlan(pair, 1);
        coordinatingLock.replacePlan(deletePlan);
        IndependentLockGate deleteHolderGate = new IndependentLockGate();
        Future<Void> deleteHolder = holdLockAndExecute(
                pair,
                deleteHolderGate,
                () -> jdbcClient.sql(
                        "DELETE FROM friend_requests WHERE id = :requestId"
                )
                        .param("requestId", requestId)
                        .update()
        );
        try {
            awaitLatch(
                    deleteHolderGate.acquired(),
                    "delete holder lock acquisition"
            );
            Future<Outcome> waiter = submit(() -> capture(
                    () -> service.accept(recipientId, requestId)
            ));
            awaitEntered(deletePlan.gate(0));
            awaitDatabaseBlocking(
                    deletePlan.gate(0).backendPid(),
                    deleteHolderGate.backendPid()
            );

            deleteHolderGate.release();
            await(deleteHolder);
            awaitAcquired(deletePlan.gate(0));
            deletePlan.gate(0).release();

            assertFailure(
                    await(waiter),
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );
            assertFriendshipState(pair, 0, 0);
        } finally {
            deleteHolderGate.release();
        }
    }

    @Test
    void waitingSend_revalidatesActorEligibilityAfterLockAcquisition() {
        UUID actorId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UserPair pair = UserPair.of(actorId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 1);
        IndependentLockGate holderGate = new IndependentLockGate();

        Future<Void> holder = holdLockAndExecute(
                pair,
                holderGate,
                () -> jdbcClient.sql("""
                        UPDATE users
                        SET email_verified_at = NULL
                        WHERE id = :actorId
                        """)
                        .param("actorId", actorId)
                        .update()
        );
        try {
            awaitLatch(holderGate.acquired(), "independent lock acquisition");

            Future<Outcome> waiter = submit(() -> capture(
                    () -> service.send(actorId, recipientId)
            ));
            awaitEntered(plan.gate(0));
            awaitDatabaseBlocking(
                    plan.gate(0).backendPid(),
                    holderGate.backendPid()
            );

            holderGate.release();
            await(holder);
            awaitAcquired(plan.gate(0));
            plan.gate(0).release();

            assertFailure(
                    await(waiter),
                    FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
            );
            assertThat(requestCount(pair)).isZero();
        } finally {
            holderGate.release();
        }
    }

    @Test
    void serviceCall_propagatesThreeSecondLockContention() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 2);

        Future<Outcome> holder = submit(() -> capture(
                () -> service.send(requesterId, recipientId)
        ));
        awaitAcquired(plan.gate(0));

        Future<Outcome> waiter = submit(() -> capture(
                () -> service.send(recipientId, requesterId)
        ));
        awaitEntered(plan.gate(1));
        awaitDatabaseBlocking(
                plan.gate(1).backendPid(),
                plan.gate(0).backendPid()
        );

        Outcome timedOut = await(waiter);
        assertThat(timedOut.failure())
                .isInstanceOf(RelationshipLockContentionException.class);
        assertThat(holder.isDone()).isFalse();

        plan.gate(0).release();
        Outcome committed = await(holder);
        assertThat(committed.successful()).isTrue();
        assertThat(requestCount(pair)).isEqualTo(1);
        assertFriendshipState(pair, 0, 0);
    }

    private void verifyConcurrentSend(boolean crossed) {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 2);

        Future<Outcome> holder = submit(() -> capture(
                () -> service.send(requesterId, recipientId)
        ));
        awaitAcquired(plan.gate(0));

        UUID waiterActor = crossed ? recipientId : requesterId;
        UUID waiterTarget = crossed ? requesterId : recipientId;
        Future<Outcome> waiter = submit(() -> capture(
                () -> service.send(waiterActor, waiterTarget)
        ));
        assertBlocked(plan, holder, waiter);

        plan.gate(0).release();
        Outcome first = await(holder);
        assertThat(first.successful()).isTrue();
        awaitAcquired(plan.gate(1));
        plan.gate(1).release();

        assertFailure(
                await(waiter),
                FriendRequestFailureReason.PENDING_REQUEST_EXISTS
        );
        assertThat(requestCount(pair)).isEqualTo(1);
        RequestRow row = requestRow(first.value());
        assertThat(row.id()).isEqualTo(first.value());
        assertThat(row.requesterId()).isEqualTo(requesterId);
        assertThat(row.recipientId()).isEqualTo(recipientId);
        assertThat(row.status()).isEqualTo("PENDING");
        assertThat(row.createdAt()).isEqualTo(INITIAL_TIME);
        assertThat(row.resolvedAt()).isNull();
        assertFriendshipState(pair, 0, 0);
    }

    private void verifyTerminalRace(Operation winner, Operation loser) {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = insertPendingRequest(requesterId, recipientId);
        UserPair pair = UserPair.of(requesterId, recipientId);
        LockPlan plan = coordinatingLock.plan(pair, 2);

        Future<Outcome> holder = submit(() -> capture(
                () -> invoke(winner, requesterId, recipientId, requestId)
        ));
        awaitAcquired(plan.gate(0));

        Future<Outcome> waiter = submit(() -> capture(
                () -> invoke(loser, requesterId, recipientId, requestId)
        ));
        assertBlocked(plan, holder, waiter);

        plan.gate(0).release();
        Outcome winningOutcome = await(holder);
        assertThat(winningOutcome.successful()).isTrue();
        awaitAcquired(plan.gate(1));
        plan.gate(1).release();

        assertFailure(
                await(waiter),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );

        RequestRow row = requestRow(requestId);
        assertThat(row.status()).isEqualTo(winner.status());
        assertThat(row.resolvedAt()).isEqualTo(INITIAL_TIME);
        assertImmutable(row, requestId, requesterId, recipientId);

        int expectedFriendships = winner == Operation.ACCEPT ? 1 : 0;
        assertFriendshipState(
                pair,
                expectedFriendships,
                expectedFriendships
        );
        if (winner == Operation.ACCEPT) {
            assertThat(winningOutcome.value()).isNotNull();
        }
    }

    private UUID invoke(
            Operation operation,
            UUID requesterId,
            UUID recipientId,
            UUID requestId
    ) {
        return switch (operation) {
            case ACCEPT -> service.accept(recipientId, requestId);
            case DECLINE -> {
                service.decline(recipientId, requestId);
                yield null;
            }
            case CANCEL -> {
                service.cancel(requesterId, requestId);
                yield null;
            }
        };
    }

    private void assertBlocked(
            LockPlan plan,
            Future<?> holder,
            Future<?> waiter
    ) {
        AcquisitionGate waitingGate = plan.gate(1);
        awaitEntered(waitingGate);
        awaitDatabaseBlocking(
                waitingGate.backendPid(),
                plan.gate(0).backendPid()
        );
        assertThat(waitingGate.acquired()).isFalse();
        assertThat(holder.isDone()).isFalse();
        assertThat(waiter.isDone()).isFalse();
    }

    private void awaitDatabaseBlocking(int waitingPid, int blockingPid) {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(10);

        while (System.nanoTime() < deadline) {
            Boolean blocked = jdbcClient.sql("""
                    SELECT :blockingPid = ANY(pg_blocking_pids(:waitingPid))
                    """)
                    .param("blockingPid", blockingPid)
                    .param("waitingPid", waitingPid)
                    .query(Boolean.class)
                    .single();

            if (Boolean.TRUE.equals(blocked)) {
                return;
            }

            try {
                TimeUnit.MILLISECONDS.sleep(25);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError(
                        "PostgreSQL lock inspection was interrupted",
                        exception
                );
            }
        }

        throw new AssertionError(
                "Expected PostgreSQL advisory-lock blocking was not observed"
        );
    }

    private UUID createEligibleUser() {
        return createUser(true, true);
    }

    private UUID createUser(boolean verified, boolean onboarded) {
        UUID userId = UUID.randomUUID();
        Instant createdAt = INITIAL_TIME.minus(Duration.ofDays(10));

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

    private UUID insertPendingRequest(UUID requesterId, UUID recipientId) {
        UUID requestId = UUID.randomUUID();

        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id,
                    status, created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId,
                    'PENDING', :createdAt, NULL
                )
                """)
                .param("id", requestId)
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("createdAt", dbTime(CREATED_AT))
                .update();

        return requestId;
    }

    private UUID insertDeclinedRequest(
            UUID requesterId,
            UUID recipientId,
            Instant resolvedAt
    ) {
        UUID requestId = UUID.randomUUID();

        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id,
                    status, created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId,
                    'DECLINED', :createdAt, :resolvedAt
                )
                """)
                .param("id", requestId)
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("createdAt", dbTime(CREATED_AT))
                .param("resolvedAt", dbTime(resolvedAt))
                .update();

        return requestId;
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

    private long requestCount(UserPair pair) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friend_requests
                WHERE LEAST(requester_id, recipient_id) = :lowId
                  AND GREATEST(requester_id, recipient_id) = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private long pendingRequestCount(UserPair pair) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friend_requests
                WHERE LEAST(requester_id, recipient_id) = :lowId
                  AND GREATEST(requester_id, recipient_id) = :highId
                  AND status = 'PENDING'
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private void assertFriendshipState(
            UserPair pair,
            long expectedTotal,
            long expectedActive
    ) {
        FriendshipCounts counts = jdbcClient.sql("""
                SELECT COUNT(*) AS total,
                       COUNT(*) FILTER (WHERE ended_at IS NULL) AS active
                FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query((row, rowNumber) -> new FriendshipCounts(
                        row.getLong("total"),
                        row.getLong("active")
                ))
                .single();

        assertThat(counts.total()).isEqualTo(expectedTotal);
        assertThat(counts.active()).isEqualTo(expectedActive);
    }

    private void assertImmutable(
            RequestRow row,
            UUID requestId,
            UUID requesterId,
            UUID recipientId
    ) {
        assertThat(row.id()).isEqualTo(requestId);
        assertThat(row.requesterId()).isEqualTo(requesterId);
        assertThat(row.recipientId()).isEqualTo(recipientId);
        assertThat(row.createdAt()).isEqualTo(CREATED_AT);
    }

    private void assertFailure(
            Outcome outcome,
            FriendRequestFailureReason reason
    ) {
        assertThat(outcome.successful()).isFalse();
        assertThat(outcome.failure())
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        failure -> assertThat(failure.getReason())
                                .isEqualTo(reason)
                );
    }

    private Outcome capture(Callable<UUID> operation) {
        try {
            return new Outcome(operation.call(), null);
        } catch (Throwable failure) {
            return new Outcome(null, failure);
        }
    }

    private <T> Future<T> submit(Callable<T> task) {
        return executor.submit(task);
    }

    private Future<Void> holdIndependentLock(
            UserPair pair,
            IndependentLockGate gate
    ) {
        return holdLockAndExecute(pair, gate, () -> {
        });
    }

    private Future<Void> holdLockAndExecute(
            UserPair pair,
            IndependentLockGate gate,
            Runnable beforeCommit
    ) {
        return submit(() -> {
            TransactionTemplate template = new TransactionTemplate(
                    transactionManager
            );
            template.setPropagationBehavior(
                    TransactionDefinition.PROPAGATION_REQUIRES_NEW
            );
            template.setIsolationLevel(
                    TransactionDefinition.ISOLATION_READ_COMMITTED
            );

            template.executeWithoutResult(status -> {
                gate.backendPidValue().set(
                        jdbcClient.sql("SELECT pg_backend_pid()")
                                .query(Integer.class)
                                .single()
                );
                productionLock.acquire(pair);
                gate.acquired().countDown();
                awaitLatch(
                        gate.releaseSignal(),
                        "independent lock release"
                );
                beforeCommit.run();
            });
            return null;
        });
    }

    private <T> T await(Future<T> future) {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Worker wait was interrupted", exception);
        } catch (ExecutionException exception) {
            throw new AssertionError("Worker failed unexpectedly", exception);
        } catch (TimeoutException exception) {
            future.cancel(true);
            throw new AssertionError("Worker timed out", exception);
        }
    }

    private void awaitEntered(AcquisitionGate gate) {
        awaitLatch(gate.entered(), "lock acquisition entry");
        assertThat(gate.backendPid()).isPositive();
    }

    private void awaitAcquired(AcquisitionGate gate) {
        awaitLatch(gate.lockAcquired(), "advisory lock acquisition");
        assertThat(gate.backendPid()).isPositive();
    }

    private void awaitLatch(CountDownLatch latch, String description) {
        try {
            assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as(description)
                    .isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(
                    "Test coordination was interrupted: " + description,
                    exception
            );
        }
    }

    private static OffsetDateTime dbTime(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static Instant nullableInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private enum Operation {
        ACCEPT("ACCEPTED"),
        DECLINE("DECLINED"),
        CANCEL("CANCELLED");

        private final String status;

        Operation(String status) {
            this.status = status;
        }

        private String status() {
            return status;
        }
    }

    private record Outcome(UUID value, Throwable failure) {

        private boolean successful() {
            return failure == null;
        }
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

    private record FriendshipCounts(long total, long active) {
    }

    private record IndependentLockGate(
            CountDownLatch acquired,
            CountDownLatch releaseSignal,
            AtomicInteger backendPidValue
    ) {

        private IndependentLockGate() {
            this(
                    new CountDownLatch(1),
                    new CountDownLatch(1),
                    new AtomicInteger()
            );
        }

        private int backendPid() {
            return backendPidValue.get();
        }

        private void release() {
            releaseSignal.countDown();
        }
    }

    private static final class AcquisitionGate {

        private final CountDownLatch entered = new CountDownLatch(1);

        private final CountDownLatch lockAcquired = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final AtomicInteger backendPid = new AtomicInteger();

        private CountDownLatch entered() {
            return entered;
        }

        private CountDownLatch lockAcquired() {
            return lockAcquired;
        }

        private int backendPid() {
            return backendPid.get();
        }

        private boolean acquired() {
            return lockAcquired.getCount() == 0;
        }

        private void release() {
            release.countDown();
        }
    }

    private record LockPlan(
            UserPair pair,
            List<AcquisitionGate> gates,
            AtomicInteger nextGate
    ) {

        private LockPlan(UserPair pair, int acquisitionCount) {
            this(
                    pair,
                    Stream.generate(AcquisitionGate::new)
                            .limit(acquisitionCount)
                            .toList(),
                    new AtomicInteger()
            );
        }

        private AcquisitionGate gate(int index) {
            return gates.get(index);
        }

        private AcquisitionGate next(UserPair acquiredPair) {
            assertThat(acquiredPair).isEqualTo(pair);
            int index = nextGate.getAndIncrement();
            assertThat(index).isLessThan(gates.size());
            return gates.get(index);
        }

        private void releaseAll() {
            gates.forEach(AcquisitionGate::release);
        }
    }

    static final class CoordinatingRelationshipAdvisoryLock
            implements RelationshipAdvisoryLock {

        private final RelationshipAdvisoryLock delegate;

        private final JdbcClient jdbcClient;

        private final AtomicReference<LockPlan> plan = new AtomicReference<>();

        private CoordinatingRelationshipAdvisoryLock(
                RelationshipAdvisoryLock delegate,
                JdbcClient jdbcClient
        ) {
            this.delegate = delegate;
            this.jdbcClient = jdbcClient;
        }

        @Override
        public void acquire(UserPair pair) {
            LockPlan activePlan = plan.get();

            if (activePlan == null) {
                delegate.acquire(pair);
                return;
            }

            AcquisitionGate gate = activePlan.next(pair);
            gate.backendPid.set(
                    jdbcClient.sql("SELECT pg_backend_pid()")
                            .query(Integer.class)
                            .single()
            );
            gate.entered.countDown();
            delegate.acquire(pair);
            gate.lockAcquired.countDown();
            awaitRelease(gate.release);
        }

        private LockPlan plan(UserPair pair, int acquisitionCount) {
            LockPlan newPlan = new LockPlan(pair, acquisitionCount);
            assertThat(plan.compareAndSet(null, newPlan)).isTrue();
            return newPlan;
        }

        private void replacePlan(LockPlan newPlan) {
            releaseAll();
            plan.set(newPlan);
        }

        private void releaseAll() {
            LockPlan activePlan = plan.get();
            if (activePlan != null) {
                activePlan.releaseAll();
            }
        }

        private void clearPlan() {
            releaseAll();
            plan.set(null);
        }

        private void awaitRelease(CountDownLatch release) {
            try {
                if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new AssertionError(
                            "Timed out waiting to release acquired lock"
                    );
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError(
                        "Lock coordination was interrupted",
                        exception
                );
            }
        }
    }
}
