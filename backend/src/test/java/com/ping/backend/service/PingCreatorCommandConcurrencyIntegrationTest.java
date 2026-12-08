package com.ping.backend.service;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.UpdatePingCommand;
import com.ping.backend.support.MutableClock;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.postgresql.util.PSQLException;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.BeansException;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        PingCreatorCommandConcurrencyIntegrationTest.ClockConfiguration.class,
        PingCreatorCommandConcurrencyIntegrationTest.CoordinationConfiguration.class
})
@Execution(ExecutionMode.SAME_THREAD)
class PingCreatorCommandConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-06-01T12:00:00.123456Z");

    private static final int WAIT_SECONDS = 15;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock pingConcurrencyClock() {
            return new MutableClock(INITIAL_TIME, ZoneOffset.UTC);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CoordinationConfiguration {

        @Bean
        CoordinationController pingCoordinationController() {
            return new CoordinationController();
        }

        @Bean
        @Primary
        PingOperationTime coordinatingPingOperationTime(
                Clock clock,
                CoordinationController controller
        ) {
            return new CoordinatingPingOperationTime(clock, controller);
        }

        @Bean
        static BeanPostProcessor pingRepositoryCoordinationPostProcessor(
                CoordinationController controller
        ) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName)
                        throws BeansException {
                    if (bean instanceof FriendshipRepository) {
                        return wrapWithInterceptor(bean, invocation -> {
                            String name = invocation.getMethod().getName();
                            if ("lockActiveFriendshipsForShareOrdered".equals(name)) {
                                controller.awaitBeforeSelectedLock();
                            }
                            Object result = invocation.proceed();
                            if ("flush".equals(name)) {
                                controller.awaitAfterFriendshipFlush();
                            }
                            return result;
                        });
                    }
                    if (bean instanceof UserBlockRepository) {
                        return wrapWithInterceptor(bean, invocation -> {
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

        private static Object wrapWithInterceptor(Object target, MethodInterceptor interceptor) {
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
    private PingRepository pingRepository;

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
        clock.setInstant(INITIAL_TIME);
        coordination.reset();
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        coordination.reset();
        executor.shutdownNow();
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void selectedCreateVsUnfriend_serializesCleanlyInBothOrders() throws Exception {
        UUID creator = createEligibleUser("cu_a");
        UUID recipient = createEligibleUser("cu_b");
        UUID f1 = insertActiveFriendship(creator, recipient, INITIAL_TIME.minusSeconds(120));

        // Order A: Create acquires FOR SHARE first; Unfriend waits on F1 FOR NO KEY UPDATE
        PauseGate createHoldAfterLock = coordination.armAfterPostLockClockGate(null);
        Future<UUID> createFuture = submit(() -> pingService.createPing(creator, selectedCreateCommand(recipient, null)));
        assertThat(createHoldAfterLock.awaitReached()).isTrue();

        Future<Void> unfriendFuture = submit(() -> {
            friendManagementService.unfriend(creator, recipient);
            return null;
        });
        assertBlockedOnRelation("friendships");

        createHoldAfterLock.release();
        UUID createdPingId = createFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);
        unfriendFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(createdPingId).isNotNull();
        assertThat(isFriendshipEnded(f1)).isTrue();

        // Order B: Unfriend acquires FOR NO KEY UPDATE first; Create waits, sees F1 ended -> atomic fail
        UUID f2 = insertActiveFriendship(creator, recipient, INITIAL_TIME.minusSeconds(30));
        assertThat(f2).isNotEqualTo(f1);
        long pingCountBeforeOrderB = countPingsByCreator(creator);

        PauseGate unfriendHoldAfterFlush = coordination.armAfterFriendshipFlushGate();
        Future<Void> unfriendOrderB = submit(() -> {
            friendManagementService.unfriend(creator, recipient);
            return null;
        });
        assertThat(unfriendHoldAfterFlush.awaitReached()).isTrue();

        Future<UUID> blockedCreate = submit(() -> pingService.createPing(creator, selectedCreateCommand(recipient, null)));
        assertBlockedOnRelation("friendships");

        unfriendHoldAfterFlush.release();
        unfriendOrderB.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> getFuture(blockedCreate))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE));
        assertThat(countPingsByCreator(creator)).isEqualTo(pingCountBeforeOrderB);
    }

    @Test
    void selectedCreateVsBlock_serializesCleanlyInBothOrders() throws Exception {
        UUID creator = createEligibleUser("cb_a");
        UUID recipient = createEligibleUser("cb_b");
        insertActiveFriendship(creator, recipient, INITIAL_TIME.minusSeconds(120));

        // Order 1: Create acquires FOR SHARE first -> Block waits on F1 -> Create commits -> Block completes
        PauseGate createHoldAfterLock = coordination.armAfterPostLockClockGate(null);
        Future<UUID> createFirst = submit(() -> pingService.createPing(creator, selectedCreateCommand(recipient, null)));
        assertThat(createHoldAfterLock.awaitReached()).isTrue();

        Future<Void> blockWaiter = submit(() -> {
            friendManagementService.block(recipient, creator);
            return null;
        });
        assertBlockedOnRelation("friendships");

        createHoldAfterLock.release();
        UUID pingId = createFirst.get(WAIT_SECONDS, TimeUnit.SECONDS);
        blockWaiter.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(pingId).isNotNull();

        // Order 2: Block flushes FOR NO KEY UPDATE + UserBlock first -> waiting Create aborts atomically
        UUID creator2 = createEligibleUser("cb_c");
        UUID recipient2 = createEligibleUser("cb_d");
        insertActiveFriendship(creator2, recipient2, INITIAL_TIME.minusSeconds(120));

        PauseGate blockHoldAfterFlush = coordination.armAfterBlockFlushGate();
        Future<Void> blockFirst = submit(() -> {
            friendManagementService.block(recipient2, creator2);
            return null;
        });
        assertThat(blockHoldAfterFlush.awaitReached()).isTrue();

        Future<UUID> blockedCreate = submit(() -> pingService.createPing(creator2, selectedCreateCommand(recipient2, null)));
        assertBlockedOnRelation("friendships");

        blockHoldAfterFlush.release();
        blockFirst.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> getFuture(blockedCreate))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE));
        assertThat(countPingsByCreator(creator2)).isZero();
    }

    @Test
    void selectedCreate_whenF1ReplacedByF2WhileWaiting_failsClosedWithoutSwitchingToF2() throws Exception {
        UUID creator = createEligibleUser("f1f2_a");
        UUID recipient = createEligibleUser("f1f2_b");
        insertActiveFriendship(creator, recipient, INITIAL_TIME.minusSeconds(120));

        PauseGate pauseBeforeLock = coordination.armBeforeSelectedLockGate();
        Future<UUID> createFuture = submit(() -> pingService.createPing(creator, selectedCreateCommand(recipient, null)));
        assertThat(pauseBeforeLock.awaitReached()).isTrue();

        friendManagementService.unfriend(creator, recipient);
        UUID reqId = friendRequestService.send(creator, recipient);
        UUID f2 = friendRequestService.accept(recipient, reqId);
        assertThat(isFriendshipEnded(f2)).isFalse();

        pauseBeforeLock.release();

        assertThatThrownBy(() -> getFuture(createFuture))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE));
        assertThat(countPingsByCreator(creator)).isZero();
    }

    @Test
    void editVsEdit_disjointFieldsPreserveBothChangesSequentiallyViaFreshPostLockState() throws Exception {
        UUID creator = createEligibleUser("ee_host");
        UUID pingId = pingService.createPing(creator, new CreatePingCommand(
                "Disjoint", PingCategory.COFFEE, "Loc A", "Note B",
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));

        PauseGate edit1Hold = coordination.armAfterPostLockClockGate(() -> clock.setInstant(INITIAL_TIME.plusSeconds(20)));
        Future<Void> edit1 = submit(() -> {
            pingService.editPing(creator, pingId, UpdatePingCommand.locationOnly("Loc Updated"));
            return null;
        });
        assertThat(edit1Hold.awaitReached()).isTrue();

        Future<Void> edit2 = submit(() -> {
            clock.setInstant(INITIAL_TIME.plusSeconds(40));
            pingService.editPing(creator, pingId, UpdatePingCommand.noteOnly("Note Updated"));
            return null;
        });
        assertBlockedOnRelation("pings");

        edit1Hold.release();
        edit1.get(WAIT_SECONDS, TimeUnit.SECONDS);
        edit2.get(WAIT_SECONDS, TimeUnit.SECONDS);

        Ping latest = readPing(pingId);
        assertThat(latest.getLocationText()).isEqualTo("Loc Updated");
        assertThat(latest.getNote()).isEqualTo("Note Updated");
    }

    @Test
    void editVsCancel_bothOrdersSerializeCleanly() throws Exception {
        UUID creator = createEligibleUser("ec_host");

        // Order 1: Edit acquires FOR UPDATE first -> Cancel waits -> Edit commits, Cancel succeeds
        UUID pingId1 = pingService.createPing(creator, allFriendsCommand(60, null));
        PauseGate editHold = coordination.armAfterPostLockClockGate(() -> clock.setInstant(INITIAL_TIME.plusSeconds(10)));
        Future<Void> editFirst = submit(() -> {
            pingService.editPing(creator, pingId1, UpdatePingCommand.locationOnly("Saved Edit"));
            return null;
        });
        assertThat(editHold.awaitReached()).isTrue();

        Future<Void> cancelSecond = submit(() -> {
            clock.setInstant(INITIAL_TIME.plusSeconds(20));
            pingService.cancelPing(creator, pingId1);
            return null;
        });
        assertBlockedOnRelation("pings");

        editHold.release();
        editFirst.get(WAIT_SECONDS, TimeUnit.SECONDS);
        cancelSecond.get(WAIT_SECONDS, TimeUnit.SECONDS);

        Ping res1 = readPing(pingId1);
        assertThat(res1.getStatus()).isEqualTo(PingStatus.CANCELLED);
        assertThat(res1.getLocationText()).isEqualTo("Saved Edit");

        // Order 2: Cancel acquires FOR UPDATE first -> Edit waits -> Cancel commits, Edit gets PING_NOT_ACTIVE
        clock.setInstant(INITIAL_TIME.plusSeconds(100));
        UUID pingId2 = pingService.createPing(creator, allFriendsCommand(60, null));
        PauseGate cancelHold = coordination.armAfterPostLockClockGate(() -> clock.setInstant(INITIAL_TIME.plusSeconds(110)));
        Future<Void> cancelFirst = submit(() -> {
            pingService.cancelPing(creator, pingId2);
            return null;
        });
        assertThat(cancelHold.awaitReached()).isTrue();

        Future<Void> editSecond = submit(() -> {
            clock.setInstant(INITIAL_TIME.plusSeconds(120));
            pingService.editPing(creator, pingId2, UpdatePingCommand.locationOnly("Rejected Edit"));
            return null;
        });
        assertBlockedOnRelation("pings");

        cancelHold.release();
        cancelFirst.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> getFuture(editSecond))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
        Ping res2 = readPing(pingId2);
        assertThat(res2.getStatus()).isEqualTo(PingStatus.CANCELLED);
        assertThat(res2.getLocationText()).isEqualTo("Initial Loc");
    }

    @Test
    void postLockClock_derivesSelectedLifetimeAndRejectsCommandsWaitingPastExpiresAt() throws Exception {
        UUID creator = createEligibleUser("clk_a");
        UUID friend = createEligibleUser("clk_b");
        insertActiveFriendship(creator, friend, INITIAL_TIME.minusSeconds(60));

        // 1. Selected Create waits; Clock advances +5m while waiting -> createdAt & expiresAt use post-lock time
        PauseGate beforeSelectedLock = coordination.armBeforeSelectedLockGate();
        Future<UUID> createFuture = submit(() -> pingService.createPing(creator, selectedCreateCommand(friend, null)));
        assertThat(beforeSelectedLock.awaitReached()).isTrue();

        Instant waitedNow = INITIAL_TIME.plus(Duration.ofMinutes(5));
        clock.setInstant(waitedNow);
        beforeSelectedLock.release();

        UUID pingId = createFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);
        Ping created = readPing(pingId);
        assertThat(created.getCreatedAt()).isEqualTo(waitedNow);
        assertThat(created.getExpiresAt()).isEqualTo(waitedNow.plus(Duration.ofMinutes(30)));

        // 2. Selected Create with tight startsAt fails INVALID_PING_SCHEDULE if wait pushes now > startsAt + 60s
        PauseGate beforeScheduleLock = coordination.armBeforeSelectedLockGate();
        Instant tightStartsAt = waitedNow;
        Future<UUID> scheduleFail = submit(() -> pingService.createPing(creator, selectedCreateCommand(friend, tightStartsAt)));
        assertThat(beforeScheduleLock.awaitReached()).isTrue();
        clock.advance(Duration.ofSeconds(61));
        beforeScheduleLock.release();

        assertThatThrownBy(() -> getFuture(scheduleFail))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.INVALID_PING_SCHEDULE));

        // 3. Edit and Cancel waiting across expiresAt reject with PING_NOT_ACTIVE cleanly
        UUID lockPingId = pingService.createPing(creator, allFriendsCommand(15, clock.instant()));
        Instant expiry = readPing(lockPingId).getExpiresAt();

        CountDownLatch editHolderLocked = new CountDownLatch(1);
        CountDownLatch editHolderRelease = new CountDownLatch(1);
        Future<Void> lockHolder = holdPingLock(lockPingId, editHolderLocked, editHolderRelease);
        assertThat(editHolderLocked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

        Future<Void> waitingEdit = submit(() -> {
            pingService.editPing(creator, lockPingId, UpdatePingCommand.locationOnly("Too Late"));
            return null;
        });
        assertBlockedOnRelation("pings");

        clock.setInstant(expiry);
        editHolderRelease.countDown();
        lockHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> getFuture(waitingEdit))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));

        assertThatThrownBy(() -> pingService.cancelPing(creator, lockPingId))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
    }

    @Test
    void scopedLockTimeout_propagatesPingLockContentionWithoutTranslatingToRecipientOrLifecycleError() throws Exception {
        UUID creator = createEligibleUser("to_a");
        UUID friend = createEligibleUser("to_b");
        UUID f1 = insertActiveFriendship(creator, friend, INITIAL_TIME.minusSeconds(60));
        UUID pingId = pingService.createPing(creator, allFriendsCommand(30, INITIAL_TIME));

        // 1. Ping FOR UPDATE timeout -> PingLockContentionException (55P03)
        CountDownLatch pingLocked = new CountDownLatch(1);
        CountDownLatch pingRelease = new CountDownLatch(1);
        Future<Void> pingHolder = holdPingLock(pingId, pingLocked, pingRelease);
        assertThat(pingLocked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

        Future<Void> timedOutEdit = submit(() -> {
            pingService.editPing(creator, pingId, UpdatePingCommand.locationOnly("Timeout Edit"));
            return null;
        });

        try {
            assertThatThrownBy(() -> getFuture(timedOutEdit))
                    .isInstanceOf(PingLockContentionException.class)
                    .hasCauseInstanceOf(PSQLException.class)
                    .satisfies(ex -> assertThat(((PSQLException) ex.getCause()).getSQLState()).isEqualTo("55P03"));
        } finally {
            pingRelease.countDown();
            pingHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(readPing(pingId).getLocationText()).isEqualTo("Initial Loc");

        // 2. Friendship FOR SHARE timeout -> PingLockContentionException (NOT PING_RECIPIENTS_UNAVAILABLE!)
        CountDownLatch fLocked = new CountDownLatch(1);
        CountDownLatch fRelease = new CountDownLatch(1);
        Future<Void> friendshipHolder = holdFriendshipNoKeyUpdateLock(f1, fLocked, fRelease);
        assertThat(fLocked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

        long countBefore = countPingsByCreator(creator);
        Future<UUID> timedOutCreate = submit(() -> pingService.createPing(creator, selectedCreateCommand(friend, null)));
        try {
            assertThatThrownBy(() -> getFuture(timedOutCreate))
                    .isInstanceOf(PingLockContentionException.class)
                    .hasCauseInstanceOf(PSQLException.class)
                    .satisfies(ex -> assertThat(((PSQLException) ex.getCause()).getSQLState()).isEqualTo("55P03"));
        } finally {
            fRelease.countDown();
            friendshipHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }
        assertThat(countPingsByCreator(creator)).isEqualTo(countBefore);
    }

    private Future<Void> holdPingLock(UUID pingId, CountDownLatch locked, CountDownLatch release) {
        return submit(() -> {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.executeWithoutResult(status -> {
                jdbcClient.sql("SELECT id FROM pings WHERE id = :id FOR UPDATE")
                        .param("id", pingId)
                        .query(UUID.class)
                        .single();
                locked.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            return null;
        });
    }

    private Future<Void> holdFriendshipNoKeyUpdateLock(UUID friendshipId, CountDownLatch locked, CountDownLatch release) {
        return submit(() -> {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.executeWithoutResult(status -> {
                jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                        .param("id", friendshipId)
                        .query(UUID.class)
                        .single();
                locked.countDown();
                try {
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            return null;
        });
    }

    private void assertBlockedOnRelation(String tableName) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < deadlineNanos) {
            Long blockedCount = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM pg_stat_activity a
                    WHERE a.state = 'active'
                      AND a.wait_event_type = 'Lock'
                      AND array_length(pg_blocking_pids(a.pid), 1) > 0
                      AND a.query ILIKE ('%' || :tableName || '%')
                    """)
                    .param("tableName", tableName)
                    .query(Long.class)
                    .single();
            if (blockedCount > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Timed out waiting for PostgreSQL lock contention on " + tableName);
    }

    private <T> Future<T> submit(Callable<T> task) {
        return executor.submit(task);
    }

    private static <T> T getFuture(Future<T> future) throws Exception {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof Exception checkedOrRuntime) {
                throw checkedOrRuntime;
            }
            throw ex;
        }
    }

    private CreatePingCommand selectedCreateCommand(UUID recipientId, Instant startsAt) {
        return new CreatePingCommand(
                "Selected Hangout", PingCategory.HANGOUT, "Initial Loc", "Note",
                PingAudienceType.SELECTED_FRIENDS, List.of(recipientId), startsAt, 30, 5
        );
    }

    private CreatePingCommand allFriendsCommand(int durationMinutes, Instant startsAt) {
        return new CreatePingCommand(
                "All Hangout", PingCategory.COFFEE, "Initial Loc", "Initial Note",
                PingAudienceType.ALL_FRIENDS, null, startsAt, durationMinutes, null
        );
    }

    private Ping readPing(UUID pingId) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        return tx.execute(status -> pingRepository.findById(pingId).orElseThrow());
    }

    private long countPingsByCreator(UUID creatorId) {
        return jdbcClient.sql("SELECT COUNT(*) FROM pings WHERE creator_id = :id")
                .param("id", creatorId)
                .query(Long.class)
                .single();
    }

    private boolean isFriendshipEnded(UUID friendshipId) {
        return Boolean.TRUE.equals(jdbcClient.sql(
                "SELECT ended_at IS NOT NULL FROM friendships WHERE id = :id"
        ).param("id", friendshipId).query(Boolean.class).single());
    }

    private UUID createEligibleUser(String prefix) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(INITIAL_TIME, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', :name, :ts, :ts, :ts)
                """)
                .param("id", id)
                .param("email", prefix + "-" + id + "@example.com")
                .param("name", prefix)
                .param("ts", ts)
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username, created_at, updated_at)
                VALUES (:id, :username, :ts, :ts)
                """)
                .param("id", id)
                .param("username", ("u_" + prefix + "_" + id.toString().substring(0, 6)).toLowerCase())
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private UUID insertActiveFriendship(UUID userA, UUID userB, Instant createdAt) {
        UserPair pair = UserPair.of(userA, userB);
        UUID id = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO friendships
                    (id, user_low_id, user_high_id, created_at)
                VALUES
                    (:id, :low, :high, :ts)
                """)
                .param("id", id)
                .param("low", pair.lowId())
                .param("high", pair.highId())
                .param("ts", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .update();
        return id;
    }

    static final class PauseGate {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final Runnable beforeWait;

        PauseGate(Runnable beforeWait) {
            this.beforeWait = beforeWait;
        }

        void hitAndWait() {
            if (beforeWait != null) {
                beforeWait.run();
            }
            reached.countDown();
            try {
                if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting for pause gate release");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for pause gate release", ex);
            }
        }

        boolean awaitReached() throws InterruptedException {
            return reached.await(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        void release() {
            release.countDown();
        }
    }

    static final class CoordinationController {
        private final AtomicReference<PauseGate> beforeSelectedLock = new AtomicReference<>();
        private final AtomicReference<PauseGate> afterPostLockClock = new AtomicReference<>();
        private final AtomicReference<PauseGate> afterFriendshipFlush = new AtomicReference<>();
        private final AtomicReference<PauseGate> afterBlockFlush = new AtomicReference<>();

        PauseGate armBeforeSelectedLockGate() {
            PauseGate gate = new PauseGate(null);
            beforeSelectedLock.set(gate);
            return gate;
        }

        PauseGate armAfterPostLockClockGate(Runnable beforeWait) {
            PauseGate gate = new PauseGate(beforeWait);
            afterPostLockClock.set(gate);
            return gate;
        }

        PauseGate armAfterFriendshipFlushGate() {
            PauseGate gate = new PauseGate(null);
            afterFriendshipFlush.set(gate);
            return gate;
        }

        PauseGate armAfterBlockFlushGate() {
            PauseGate gate = new PauseGate(null);
            afterBlockFlush.set(gate);
            return gate;
        }

        void awaitBeforeSelectedLock() {
            PauseGate gate = beforeSelectedLock.getAndSet(null);
            if (gate != null) {
                gate.hitAndWait();
            }
        }

        void awaitAfterPostLockClock() {
            PauseGate gate = afterPostLockClock.getAndSet(null);
            if (gate != null) {
                gate.hitAndWait();
            }
        }

        void awaitAfterFriendshipFlush() {
            PauseGate gate = afterFriendshipFlush.getAndSet(null);
            if (gate != null) {
                gate.hitAndWait();
            }
        }

        void awaitAfterBlockFlush() {
            PauseGate gate = afterBlockFlush.getAndSet(null);
            if (gate != null) {
                gate.hitAndWait();
            }
        }

        void reset() {
            releaseAndClear(beforeSelectedLock);
            releaseAndClear(afterPostLockClock);
            releaseAndClear(afterFriendshipFlush);
            releaseAndClear(afterBlockFlush);
        }

        private static void releaseAndClear(AtomicReference<PauseGate> ref) {
            PauseGate gate = ref.getAndSet(null);
            if (gate != null) {
                gate.release();
            }
        }
    }

    static class CoordinatingPingOperationTime extends PingOperationTime {

        private final CoordinationController controller;

        CoordinatingPingOperationTime(Clock clock, CoordinationController controller) {
            super(clock);
            this.controller = controller;
        }

        @Override
        public Instant captureNow() {
            controller.awaitAfterPostLockClock();
            return super.captureNow();
        }
    }
}
