package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.support.MutableClock;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=10",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import({
        PingParticipationConcurrencyIntegrationTest.ClockConfiguration.class,
        PingParticipationConcurrencyIntegrationTest.CoordinationConfiguration.class
})
@Execution(ExecutionMode.SAME_THREAD)
class PingParticipationConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00.123456Z");
    private static final int WAIT_SECONDS = 15;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {
        @Bean
        @Primary
        MutableClock participationConcurrencyClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CoordinationConfiguration {

        @Bean
        CoordinationController participationCoordination(ObjectProvider<JdbcClient> jdbcClientProvider) {
            return new CoordinationController(jdbcClientProvider);
        }

        @Bean
        @Primary
        PingOperationTime coordinatingParticipationOperationTime(Clock clock, CoordinationController controller) {
            return new PingOperationTime(clock) {
                @Override
                public Instant captureNow() {
                    Instant captured = super.captureNow();
                    if (controller.consumePostLockReady()) {
                        controller.awaitAfterPostLockClock();
                    }
                    return captured;
                }
            };
        }

        @Bean
        static BeanPostProcessor participationRepositoryCoordinationPostProcessor(
                CoordinationController controller
        ) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if (bean instanceof PingRepository) {
                        return wrap(bean, invocation -> {
                            Object result = invocation.proceed();
                            if ("findByIdForUpdate".equals(invocation.getMethod().getName())) {
                                controller.markPostLockReady();
                            }
                            return result;
                        });
                    }
                    if (bean instanceof FriendshipRepository) {
                        return wrap(bean, invocation -> {
                            Object result = invocation.proceed();
                            if ("flush".equals(invocation.getMethod().getName())) {
                                controller.awaitAfterFriendshipFlush();
                            }
                            return result;
                        });
                    }
                    if (bean instanceof UserBlockRepository) {
                        return wrap(bean, invocation -> {
                            Object result = invocation.proceed();
                            if ("flush".equals(invocation.getMethod().getName())) {
                                controller.awaitAfterBlockFlush();
                            }
                            return result;
                        });
                    }
                    return bean;
                }
            };
        }

        private static Object wrap(Object target, MethodInterceptor interceptor) {
            ProxyFactory factory = new ProxyFactory(target);
            factory.setProxyTargetClass(false);
            factory.addAdvice(interceptor);
            return factory.getProxy();
        }
    }

    @Autowired
    private PingService pingService;
    @Autowired
    private FriendManagementService friendManagementService;
    @Autowired
    private FriendRequestService friendRequestService;
    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private MutableClock clock;
    @Autowired
    private CoordinationController coordination;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<UUID> createdUserIds = new ArrayList<>();
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        clock.setInstant(T0);
        coordination.reset();
        executor = Executors.newFixedThreadPool(6);
    }

    @AfterEach
    void tearDown() {
        coordination.reset();
        executor.shutdownNow();
        for (UUID id : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :id").param("id", id).update();
        }
        createdUserIds.clear();
    }

    @Test
    void joinVsJoin_finalSeatAdmitsExactlyOneParticipantAndRejectsOtherWithPingFull() throws Exception {
        UUID host = user("jj_host");
        UUID b = user("jj_b");
        UUID c = user("jj_c");
        friendship(host, b);
        friendship(host, c);
        UUID pingId = ping(host, 2, 60);

        PauseGate hold = coordination.armAfterPostLockClock();
        Future<Void> first = submitVoid(() -> pingService.joinPing(b, pingId));
        hold.awaitReached();
        Future<Void> second = submitVoid(() -> pingService.joinPing(c, pingId));
        assertBlockedByPid(hold.blockerPid(), "pings", 1);

        hold.release();
        first.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(second)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_FULL));

        assertThat(participantCount(pingId, b)).isEqualTo(1);
        assertThat(participantCount(pingId, c)).isZero();
        assertThat(authoritativeSeats(pingId)).isEqualTo(2);
    }

    @Test
    void sameActorConcurrentJoin_secondRequestIsIdempotentWithoutTimestampRewrite() throws Exception {
        UUID host = user("sa_host");
        UUID b = user("sa_b");
        UUID f1 = friendship(host, b);
        UUID pingId = ping(host, 3, 60);

        PauseGate hold = coordination.armAfterPostLockClock();
        Future<Void> first = submitVoid(() -> pingService.joinPing(b, pingId));
        hold.awaitReached();
        Future<Void> second = submitVoid(() -> pingService.joinPing(b, pingId));
        assertBlockedByPid(hold.blockerPid(), "pings", 1);

        clock.setInstant(T0.plusSeconds(60));
        hold.release();
        first.get(WAIT_SECONDS, TimeUnit.SECONDS);
        second.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(participantCount(pingId, b)).isEqualTo(1);
        ParticipantRow row = participant(pingId, b);
        assertThat(row.status()).isEqualTo("JOINED");
        assertThat(row.friendshipId()).isEqualTo(f1);
        assertThat(row.joinedAt()).isEqualTo(T0);
        assertThat(row.updatedAt()).isEqualTo(T0);
    }

    @Test
    void joinVsLeave_bothSerializedOrdersEvaluateCapacityAfterTheLockWinner() throws Exception {
        UUID host = user("jl_host");
        UUID b = user("jl_b");
        UUID c = user("jl_c");
        friendship(host, b);
        friendship(host, c);

        UUID leaveFirstPing = ping(host, 2, 60);
        pingService.joinPing(b, leaveFirstPing);
        PauseGate leaveHold = coordination.armAfterPostLockClock();
        Future<Void> leave = submitVoid(() -> pingService.leavePing(b, leaveFirstPing));
        leaveHold.awaitReached();
        Future<Void> join = submitVoid(() -> pingService.joinPing(c, leaveFirstPing));
        assertBlockedByPid(leaveHold.blockerPid(), "pings", 1);
        leaveHold.release();
        leave.get(WAIT_SECONDS, TimeUnit.SECONDS);
        join.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(participant(leaveFirstPing, b).status()).isEqualTo("LEFT");
        assertThat(participant(leaveFirstPing, c).status()).isEqualTo("JOINED");
        assertThat(authoritativeSeats(leaveFirstPing)).isEqualTo(2);

        UUID joinFirstPing = ping(host, 2, 60);
        pingService.joinPing(b, joinFirstPing);
        PauseGate joinHold = coordination.armAfterPostLockClock();
        Future<Void> fullJoin = submitVoid(() -> pingService.joinPing(c, joinFirstPing));
        joinHold.awaitReached();
        Future<Void> waitingLeave = submitVoid(() -> pingService.leavePing(b, joinFirstPing));
        assertBlockedByPid(joinHold.blockerPid(), "pings", 1);
        joinHold.release();
        assertThatThrownBy(() -> get(fullJoin)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_FULL));
        waitingLeave.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(participant(joinFirstPing, b).status()).isEqualTo("LEFT");
        assertThat(participantCount(joinFirstPing, c)).isZero();
    }

    @Test
    void joinVsCancel_bothOrdersRespectTerminalAuthorizationWithoutUniversal409() throws Exception {
        UUID host = user("jc_host");
        UUID b = user("jc_b");
        UUID c = user("jc_c");
        friendship(host, b);
        friendship(host, c);

        UUID joinWins = ping(host, 5, 60);
        PauseGate joinHold = coordination.armAfterPostLockClock();
        Future<Void> join = submitVoid(() -> pingService.joinPing(b, joinWins));
        joinHold.awaitReached();
        Future<Void> cancel = submitVoid(() -> pingService.cancelPing(host, joinWins));
        assertBlockedByPid(joinHold.blockerPid(), "pings", 1);
        joinHold.release();
        join.get(WAIT_SECONDS, TimeUnit.SECONDS);
        cancel.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(pingStatus(joinWins)).isEqualTo("CANCELLED");
        assertThat(participant(joinWins, b).status()).isEqualTo("JOINED");

        UUID cancelWins = ping(host, 5, 60);
        pingService.joinPing(b, cancelWins);
        PauseGate cancelHold = coordination.armAfterPostLockClock();
        Future<Void> cancelFirst = submitVoid(() -> pingService.cancelPing(host, cancelWins));
        cancelHold.awaitReached();
        Future<Void> neverJoined = submitVoid(() -> pingService.joinPing(c, cancelWins));
        Future<Void> validJoined = submitVoid(() -> pingService.joinPing(b, cancelWins));
        assertBlockedByPid(cancelHold.blockerPid(), "pings", 2);
        cancelHold.release();
        cancelFirst.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(neverJoined)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
        assertThatThrownBy(() -> get(validJoined)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
        assertThat(participantCount(cancelWins, c)).isZero();
        assertThat(participant(cancelWins, b).status()).isEqualTo("JOINED");
    }

    @ParameterizedTest(name = "join vs {0}")
    @ValueSource(strings = {"unfriend", "block"})
    void joinVsRelationshipTermination_bothOrdersPreserveExactGenerationStability(String kind) throws Exception {
        UUID host = user("jt_host");
        UUID b = user("jt_b");
        UUID f1 = friendship(host, b);
        UUID pingA = ping(host, 5, 60);

        PauseGate joinHold = coordination.armAfterPostLockClock();
        Future<Void> join = submitVoid(() -> pingService.joinPing(b, pingA));
        joinHold.awaitReached();
        Future<Void> termination = submitVoid(() -> terminate(kind, host, b));
        assertBlockedByPid(joinHold.blockerPid(), "friendships", 1);
        assertThat(isEnded(f1)).isFalse();
        joinHold.release();
        join.get(WAIT_SECONDS, TimeUnit.SECONDS);
        termination.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(participant(pingA, b).friendshipId()).isEqualTo(f1);
        assertThat(isEnded(f1)).isTrue();

        UUID c = user("jt_c");
        UUID fC = friendship(host, c);
        UUID pingB = ping(host, 5, 60);
        PauseGate terminationHold = armTerminationGate(kind);
        Future<Void> firstTermination = submitVoid(() -> terminate(kind, host, c));
        terminationHold.awaitReached();
        Future<Void> waitingJoin = submitVoid(() -> pingService.joinPing(c, pingB));
        assertBlockedByPid(terminationHold.blockerPid(), "friendships", 1);
        terminationHold.release();
        firstTermination.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(waitingJoin)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
        assertThat(isEnded(fC)).isTrue();
        assertThat(participantCount(pingB, c)).isZero();
    }

    @ParameterizedTest(name = "leave vs {0}")
    @ValueSource(strings = {"unfriend", "block"})
    void protectiveLeaveVsRelationshipTermination_bothOrdersWithoutEligibilityRequirement(String kind) throws Exception {
        UUID host = user("lt_host");
        UUID b = user("lt_b");
        UUID c = user("lt_c");
        friendship(host, b);
        UUID fC = friendship(host, c);
        UUID pingId = ping(host, 5, 60);
        pingService.joinPing(b, pingId);
        pingService.joinPing(c, pingId);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id IN (:a, :b)")
                .param("a", host).param("b", b).update();

        PauseGate leaveHold = coordination.armAfterPostLockClock();
        Future<Void> leave = submitVoid(() -> pingService.leavePing(b, pingId));
        leaveHold.awaitReached();
        Future<Void> termination = submitVoid(() -> terminate(kind, host, b));
        assertBlockedByPid(leaveHold.blockerPid(), "friendships", 1);
        leaveHold.release();
        leave.get(WAIT_SECONDS, TimeUnit.SECONDS);
        termination.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(participant(pingId, b).status()).isEqualTo("LEFT");

        PauseGate terminationHold = armTerminationGate(kind);
        Future<Void> firstTermination = submitVoid(() -> terminate(kind, host, c));
        terminationHold.awaitReached();
        Future<Void> waitingLeave = submitVoid(() -> pingService.leavePing(c, pingId));
        assertBlockedByPid(terminationHold.blockerPid(), "friendships", 1);
        terminationHold.release();
        firstTermination.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(waitingLeave)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
        assertThat(isEnded(fC)).isTrue();
        assertThat(participant(pingId, c).status()).isEqualTo("JOINED");
    }

    @Test
    void generationReplacementWhileWaiting_joinAndLeaveFailClosedWithoutSwitchingToF2() throws Exception {
        UUID host = user("gr_host");
        UUID b = user("gr_b");
        UUID c = user("gr_c");
        UUID fB1 = friendship(host, b);
        UUID fC1 = friendship(host, c);
        UUID joinPing = ping(host, 5, 60);
        UUID leavePing = ping(host, 5, 60);
        pingService.joinPing(c, leavePing);

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        Future<Void> holder = holdPingLock(joinPing, locked, release, holderPid, () -> {
        });
        await(locked);
        Future<Void> waitingJoin = submitVoid(() -> pingService.joinPing(b, joinPing));
        assertBlockedByPid(holderPid.get(), "pings", 1);
        friendManagementService.unfriend(host, b);
        UUID fB2 = replaceFriendship(host, b);
        release.countDown();
        holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(waitingJoin)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
        assertThat(participantCount(joinPing, b)).isZero();
        pingService.joinPing(b, joinPing);
        assertThat(participant(joinPing, b).friendshipId()).isEqualTo(fB2).isNotEqualTo(fB1);

        AtomicReference<UUID> replacement = new AtomicReference<>();
        CountDownLatch leaveLocked = new CountDownLatch(1);
        CountDownLatch leaveRelease = new CountDownLatch(1);
        AtomicInteger leaveHolderPid = new AtomicInteger();
        Future<Void> leaveHolder = holdPingLock(leavePing, leaveLocked, leaveRelease, leaveHolderPid, () ->
                jdbcClient.sql("UPDATE ping_participants SET friendship_id = :f WHERE ping_id = :p AND user_id = :u")
                        .param("f", replacement.get()).param("p", leavePing).param("u", c).update());
        await(leaveLocked);
        Future<Void> waitingLeave = submitVoid(() -> pingService.leavePing(c, leavePing));
        assertBlockedByPid(leaveHolderPid.get(), "pings", 1);
        friendManagementService.unfriend(host, c);
        replacement.set(replaceFriendship(host, c));
        leaveRelease.countDown();
        leaveHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(waitingLeave)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
        ParticipantRow after = participant(leavePing, c);
        assertThat(after.status()).isEqualTo("JOINED");
        assertThat(after.friendshipId()).isEqualTo(replacement.get()).isNotEqualTo(fC1);
    }

    @Test
    void expiryDuringPingAndFriendshipLockWaits_usesPostLockOperationTimeAndTerminalAuthorization() throws Exception {
        UUID host = user("ex_host");
        UUID joined = user("ex_joined");
        UUID never = user("ex_never");
        friendship(host, joined);
        friendship(host, never);
        UUID pingLockPing = ping(host, 5, 15);
        pingService.joinPing(joined, pingLockPing);
        Instant expiresAt = pingExpiresAt(pingLockPing);

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        Future<Void> holder = holdPingLock(pingLockPing, locked, release, holderPid, () -> {
        });
        await(locked);
        Future<Void> joinedWaiter = submitVoid(() -> pingService.joinPing(joined, pingLockPing));
        Future<Void> neverWaiter = submitVoid(() -> pingService.joinPing(never, pingLockPing));
        assertBlockedByPid(holderPid.get(), "pings", 2);
        clock.setInstant(expiresAt);
        release.countDown();
        holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(joinedWaiter)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
        assertThatThrownBy(() -> get(neverWaiter)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
        assertThat(participantCount(pingLockPing, never)).isZero();

        clock.setInstant(T0);
        UUID joined2 = user("ex_joined2");
        UUID never2 = user("ex_never2");
        UUID fJoined = friendship(host, joined2);
        UUID fNever = friendship(host, never2);
        UUID friendshipLockPing1 = ping(host, 5, 15);
        UUID friendshipLockPing2 = ping(host, 5, 15);
        pingService.joinPing(joined2, friendshipLockPing1);

        CountDownLatch fLockedA = new CountDownLatch(1);
        CountDownLatch fLockedB = new CountDownLatch(1);
        CountDownLatch fRelease = new CountDownLatch(1);
        AtomicInteger holderAPid = new AtomicInteger();
        AtomicInteger holderBPid = new AtomicInteger();
        Future<Void> holderA = holdFriendshipLock(fJoined, fLockedA, fRelease, holderAPid);
        Future<Void> holderB = holdFriendshipLock(fNever, fLockedB, fRelease, holderBPid);
        await(fLockedA);
        await(fLockedB);
        Future<Void> joinedFWaiter = submitVoid(() -> pingService.joinPing(joined2, friendshipLockPing1));
        Future<Void> neverFWaiter = submitVoid(() -> pingService.joinPing(never2, friendshipLockPing2));
        assertBlockedByPid(holderAPid.get(), "friendships", 1);
        assertBlockedByPid(holderBPid.get(), "friendships", 1);
        clock.setInstant(pingExpiresAt(friendshipLockPing1));
        fRelease.countDown();
        holderA.get(WAIT_SECONDS, TimeUnit.SECONDS);
        holderB.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThatThrownBy(() -> get(joinedFWaiter)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
        assertThatThrownBy(() -> get(neverFWaiter)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
        assertThat(participantCount(friendshipLockPing2, never2)).isZero();
    }

    @Test
    void scopedLockTimeouts_preserveSqlStateAndNeverMisclassifyAsFullOrInaccessible() throws Exception {
        UUID host = user("to_host");
        UUID b = user("to_b");
        UUID c = user("to_c");
        UUID fB = friendship(host, b);
        UUID fC = friendship(host, c);
        UUID pingId = ping(host, 2, 60);
        pingService.joinPing(b, pingId);

        CountDownLatch pingLocked = new CountDownLatch(1);
        CountDownLatch pingRelease = new CountDownLatch(1);
        Future<Void> pingHolder = holdPingLock(pingId, pingLocked, pingRelease, new AtomicInteger(), () -> {
        });
        await(pingLocked);
        Future<Void> pingTimeout = submitVoid(() -> pingService.joinPing(c, pingId));
        try {
            assertThatThrownBy(() -> get(pingTimeout)).isInstanceOf(PingLockContentionException.class)
                    .hasCauseInstanceOf(PSQLException.class)
                    .satisfies(ex -> assertThat(((PSQLException) ex.getCause()).getSQLState()).isEqualTo("55P03"));
        } finally {
            pingRelease.countDown();
            pingHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(participantCount(pingId, c)).isZero();

        CountDownLatch fLocked = new CountDownLatch(1);
        CountDownLatch fRelease = new CountDownLatch(1);
        Future<Void> fHolder = holdFriendshipLock(fB, fLocked, fRelease, new AtomicInteger());
        await(fLocked);
        Future<Void> leaveTimeout = submitVoid(() -> pingService.leavePing(b, pingId));
        try {
            assertThatThrownBy(() -> get(leaveTimeout)).isInstanceOf(PingLockContentionException.class)
                    .hasCauseInstanceOf(PSQLException.class)
                    .satisfies(ex -> assertThat(((PSQLException) ex.getCause()).getSQLState()).isEqualTo("55P03"));
        } finally {
            fRelease.countDown();
            fHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(participant(pingId, b).status()).isEqualTo("JOINED");

        CountDownLatch cLocked = new CountDownLatch(1);
        CountDownLatch cRelease = new CountDownLatch(1);
        Future<Void> cHolder = holdFriendshipLock(fC, cLocked, cRelease, new AtomicInteger());
        await(cLocked);
        Future<Void> joinTimeout = submitVoid(() -> pingService.joinPing(c, pingId));
        try {
            assertThatThrownBy(() -> get(joinTimeout)).isInstanceOf(PingLockContentionException.class)
                    .hasCauseInstanceOf(PSQLException.class);
        } finally {
            cRelease.countDown();
            cHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(participantCount(pingId, c)).isZero();
    }

    @Test
    void synchronizationHelpers_failExplicitlyOnExpiredDeadline() {
        CountDownLatch unreached = new CountDownLatch(1);
        assertThatThrownBy(() -> await(unreached, 10L))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("synchronization latch");

        PauseGate expiredGate = new PauseGate(null, 10L);
        assertThatThrownBy(expiredGate::awaitReached)
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("PauseGate");
        assertThatThrownBy(expiredGate::hitAndWait)
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("PauseGate");
    }

    private void terminate(String kind, UUID host, UUID other) {
        if ("block".equals(kind)) {
            friendManagementService.block(other, host);
        } else {
            friendManagementService.unfriend(host, other);
        }
    }

    private PauseGate armTerminationGate(String kind) {
        return "block".equals(kind) ? coordination.armAfterBlockFlush() : coordination.armAfterFriendshipFlush();
    }

    private UUID replaceFriendship(UUID host, UUID other) {
        UUID requestId = friendRequestService.send(host, other);
        return friendRequestService.accept(other, requestId);
    }

    private Future<Void> holdPingLock(
            UUID pingId,
            CountDownLatch locked,
            CountDownLatch release,
            AtomicInteger holderPid,
            Runnable beforeCommit
    ) {
        return submitVoid(() -> {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.executeWithoutResult(status -> {
                holderPid.set(jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single());
                jdbcClient.sql("SELECT id FROM pings WHERE id = :id FOR UPDATE").param("id", pingId)
                        .query(UUID.class).single();
                locked.countDown();
                await(release);
                beforeCommit.run();
            });
        });
    }

    private Future<Void> holdFriendshipLock(
            UUID friendshipId,
            CountDownLatch locked,
            CountDownLatch release,
            AtomicInteger holderPid
    ) {
        return submitVoid(() -> {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.executeWithoutResult(status -> {
                holderPid.set(jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single());
                jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                        .param("id", friendshipId).query(UUID.class).single();
                locked.countDown();
                await(release);
            });
        });
    }

    private static void await(CountDownLatch latch) {
        await(latch, TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    }

    private static void await(CountDownLatch latch, long timeoutMillis) {
        try {
            if (!latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("Timed out waiting for synchronization latch");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for synchronization latch", ex);
        }
    }

    private void assertBlockedByPid(int blockerPid, String tableName, long minimumWaiters)
            throws InterruptedException {
        assertThat(blockerPid).isPositive();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            Long blocked = jdbcClient.sql("""
                    WITH RECURSIVE blocking_chain(pid) AS (
                        SELECT CAST(:blockerPid AS integer)
                        UNION
                        SELECT a.pid
                        FROM pg_stat_activity a
                        JOIN blocking_chain b ON b.pid = ANY(pg_blocking_pids(a.pid))
                        WHERE a.state = 'active'
                          AND a.wait_event_type = 'Lock'
                          AND a.pid <> :blockerPid
                          AND a.query ILIKE ('%' || :tableName || '%')
                    )
                    SELECT COUNT(*)
                    FROM blocking_chain
                    WHERE pid <> :blockerPid
                    """)
                    .param("blockerPid", blockerPid)
                    .param("tableName", tableName)
                    .query(Long.class)
                    .single();
            if (blocked >= minimumWaiters) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError(
                "Timed out waiting for PostgreSQL lock contention on " + tableName
                        + " blocked by PID " + blockerPid
        );
    }

    private Future<Void> submitVoid(Runnable task) {
        return executor.submit(() -> {
            task.run();
            return null;
        });
    }

    private static <T> T get(Future<T> future) throws Exception {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw ex;
        }
    }

    private UUID ping(UUID host, Integer capacity, int durationMinutes) {
        return pingService.createPing(host, new CreatePingCommand("Ping", PingCategory.OTHER, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, durationMinutes, capacity));
    }

    private long authoritativeSeats(UUID pingId) {
        return 1 + jdbcClient.sql("""
                SELECT COUNT(*) FROM ping_participants pp
                JOIN pings pg ON pg.id = pp.ping_id
                JOIN friendships f ON f.id = pp.friendship_id
                WHERE pp.ping_id = :id AND pp.status = 'JOINED' AND pp.user_id <> pg.creator_id
                  AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
                  AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
                  AND f.ended_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM user_blocks b
                      WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = pp.user_id)
                         OR (b.blocker_id = pp.user_id AND b.blocked_id = pg.creator_id))
                """).param("id", pingId).query(Long.class).single();
    }

    private long participantCount(UUID pingId, UUID userId) {
        return jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :p AND user_id = :u")
                .param("p", pingId).param("u", userId).query(Long.class).single();
    }

    private String pingStatus(UUID pingId) {
        return jdbcClient.sql("SELECT status FROM pings WHERE id = :id").param("id", pingId)
                .query(String.class).single();
    }

    private Instant pingExpiresAt(UUID pingId) {
        return jdbcClient.sql("SELECT expires_at FROM pings WHERE id = :id").param("id", pingId)
                .query((rs, n) -> rs.getObject("expires_at", OffsetDateTime.class).toInstant()).single();
    }

    private boolean isEnded(UUID friendshipId) {
        return Boolean.TRUE.equals(jdbcClient.sql("SELECT ended_at IS NOT NULL FROM friendships WHERE id = :id")
                .param("id", friendshipId).query(Boolean.class).single());
    }

    private record ParticipantRow(UUID friendshipId, String status, Instant joinedAt, Instant updatedAt) {
    }

    private ParticipantRow participant(UUID pingId, UUID userId) {
        return jdbcClient.sql("""
                SELECT friendship_id, status, joined_at, updated_at
                FROM ping_participants WHERE ping_id = :p AND user_id = :u
                """).param("p", pingId).param("u", userId)
                .query((rs, n) -> new ParticipantRow(rs.getObject("friendship_id", UUID.class),
                        rs.getString("status"),
                        rs.getObject("joined_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("updated_at", OffsetDateTime.class).toInstant())).single();
    }

    private UUID user(String prefix) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(T0, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, display_name, created_at, updated_at, email_verified_at)
                VALUES (:id, :email, 'hash', :name, :ts, :ts, :ts)
                """).param("id", id).param("email", prefix + "-" + id + "@example.com")
                .param("name", prefix).param("ts", ts).update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username, created_at, updated_at)
                VALUES (:id, :u, :ts, :ts)
                """).param("id", id).param("u", ("u_" + prefix + "_" + id.toString().substring(0, 6)).toLowerCase())
                .param("ts", ts).update();
        createdUserIds.add(id);
        return id;
    }

    private UUID friendship(UUID x, UUID y) {
        UserPair pair = UserPair.of(x, y);
        UUID id = UUID.randomUUID();
        jdbcClient.sql("INSERT INTO friendships (id, user_low_id, user_high_id, created_at) VALUES (:id, :l, :h, :ts)")
                .param("id", id).param("l", pair.lowId()).param("h", pair.highId())
                .param("ts", OffsetDateTime.ofInstant(T0.minus(Duration.ofMinutes(10)), ZoneOffset.UTC)).update();
        return id;
    }

    static final class PauseGate {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger holderPid = new AtomicInteger();
        private final ObjectProvider<JdbcClient> jdbcClientProvider;
        private final long timeoutMillis;

        PauseGate(ObjectProvider<JdbcClient> jdbcClientProvider, long timeoutMillis) {
            this.jdbcClientProvider = jdbcClientProvider;
            this.timeoutMillis = timeoutMillis;
        }

        void hitAndWait() {
            JdbcClient client = jdbcClientProvider == null ? null : jdbcClientProvider.getIfAvailable();
            if (client != null) {
                Integer pid = client.sql("SELECT pg_backend_pid()").query(Integer.class).single();
                if (pid != null) {
                    holderPid.set(pid);
                }
            }
            reached.countDown();
            try {
                if (!release.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    throw new AssertionError("Timed out waiting for PauseGate release");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting at PauseGate", ex);
            }
        }

        void awaitReached() {
            try {
                if (!reached.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    throw new AssertionError("Timed out waiting for PauseGate arrival");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for PauseGate arrival", ex);
            }
        }

        int blockerPid() {
            return holderPid.get();
        }

        void release() {
            release.countDown();
        }
    }

    static final class CoordinationController {
        private final ObjectProvider<JdbcClient> jdbcClientProvider;
        private final ThreadLocal<Boolean> postLockReady = ThreadLocal.withInitial(() -> Boolean.FALSE);
        private final AtomicReference<PauseGate> afterClock = new AtomicReference<>();
        private final AtomicReference<PauseGate> afterFriendshipFlush = new AtomicReference<>();
        private final AtomicReference<PauseGate> afterBlockFlush = new AtomicReference<>();

        CoordinationController(ObjectProvider<JdbcClient> jdbcClientProvider) {
            this.jdbcClientProvider = jdbcClientProvider;
        }

        void markPostLockReady() {
            postLockReady.set(Boolean.TRUE);
        }

        boolean consumePostLockReady() {
            boolean ready = Boolean.TRUE.equals(postLockReady.get());
            postLockReady.remove();
            return ready;
        }

        PauseGate armAfterPostLockClock() {
            PauseGate gate = new PauseGate(jdbcClientProvider, TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            afterClock.set(gate);
            return gate;
        }

        PauseGate armAfterFriendshipFlush() {
            PauseGate gate = new PauseGate(jdbcClientProvider, TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            afterFriendshipFlush.set(gate);
            return gate;
        }

        PauseGate armAfterBlockFlush() {
            PauseGate gate = new PauseGate(jdbcClientProvider, TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            afterBlockFlush.set(gate);
            return gate;
        }

        void awaitAfterPostLockClock() {
            fire(afterClock);
        }

        void awaitAfterFriendshipFlush() {
            fire(afterFriendshipFlush);
        }

        void awaitAfterBlockFlush() {
            fire(afterBlockFlush);
        }

        void reset() {
            postLockReady.remove();
            clear(afterClock);
            clear(afterFriendshipFlush);
            clear(afterBlockFlush);
        }

        private static void fire(AtomicReference<PauseGate> ref) {
            PauseGate gate = ref.getAndSet(null);
            if (gate != null) {
                gate.hitAndWait();
            }
        }

        private static void clear(AtomicReference<PauseGate> ref) {
            PauseGate gate = ref.getAndSet(null);
            if (gate != null) {
                gate.release();
            }
        }
    }
}
