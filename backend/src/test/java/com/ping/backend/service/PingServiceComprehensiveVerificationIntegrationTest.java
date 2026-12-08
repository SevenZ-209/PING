package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingEffectiveStatus;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.PingDetail;
import com.ping.backend.service.model.PingFeedItem;
import com.ping.backend.service.model.PingParticipantsPage;
import com.ping.backend.service.model.UpdatePingCommand;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(PingServiceComprehensiveVerificationIntegrationTest.VerificationConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class PingServiceComprehensiveVerificationIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    @DynamicPropertySource
    static void registerDatasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00.123456Z");
    private static final long WAIT_SECONDS = 10L;

    @TestConfiguration(proxyBeanMethods = false)
    static class VerificationConfiguration {

        @Bean
        @Primary
        MutableClock pingComprehensiveVerificationClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }

        @Bean
        CommandCoordinator commandCoordinator() {
            return new CommandCoordinator();
        }

        @Bean
        BeanPostProcessor pingRepositoryLockInterceptor(CommandCoordinator coordinator) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof PingRepository target) {
                        return Proxy.newProxyInstance(
                                PingRepository.class.getClassLoader(),
                                new Class<?>[]{PingRepository.class},
                                (proxy, method, args) -> {
                                    Object result = method.invoke(target, args);
                                    if ("findByIdForUpdate".equals(method.getName())) {
                                        coordinator.markForUpdateAcquired();
                                    }
                                    return result;
                                }
                        );
                    }
                    return bean;
                }
            };
        }

        @Bean
        @Primary
        PingOperationTime coordinatedOperationTime(
                MutableClock clock,
                JdbcClient jdbcClient,
                CommandCoordinator coordinator
        ) {
            return new PingOperationTime(clock) {
                @Override
                public Instant captureNow() {
                    coordinator.onPostLockOperationTime(jdbcClient);
                    return super.captureNow();
                }
            };
        }
    }

    static final class CommandCoordinator {

        private final ThreadLocal<PauseGate> gateHolder = new ThreadLocal<>();
        private final ThreadLocal<Boolean> forUpdateAcquired = new ThreadLocal<>();

        void armPostLockGateForCurrentThread(PauseGate gate) {
            forUpdateAcquired.remove();
            gateHolder.set(gate);
        }

        void clearCurrentThread() {
            forUpdateAcquired.remove();
            gateHolder.remove();
        }

        void markForUpdateAcquired() {
            if (gateHolder.get() != null) {
                forUpdateAcquired.set(Boolean.TRUE);
            }
        }

        void onPostLockOperationTime(JdbcClient jdbcClient) {
            PauseGate gate = gateHolder.get();
            if (gate != null && Boolean.TRUE.equals(forUpdateAcquired.get())) {
                forUpdateAcquired.remove();
                gateHolder.remove();
                int pid = jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
                gate.hitAndWait(pid);
            }
        }
    }

    static final class PauseGate {

        private final String label;
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger holderPid = new AtomicInteger();

        PauseGate(String label) {
            this.label = label;
        }

        void hitAndWait(int pid) {
            holderPid.set(pid);
            reached.countDown();
            awaitLatch(release, label + " release");
        }

        void awaitReached() {
            awaitLatch(reached, label + " reached");
        }

        int holderPid() {
            return holderPid.get();
        }

        void release() {
            release.countDown();
        }
    }

    @Autowired
    private PingService pingService;

    @Autowired
    private PingQueryService pingQueryService;

    @Autowired
    private FriendRequestService friendRequestService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock clock;

    @Autowired
    private CommandCoordinator coordinator;

    private ExecutorService executor;
    private CountDownLatch activeRelease;
    private PauseGate activePauseGate;

    @BeforeEach
    void setUp() {
        clock.setInstant(T0);
        executor = Executors.newFixedThreadPool(3);
        jdbcClient.sql("""
                TRUNCATE TABLE ping_participants, ping_recipients, pings,
                               friendships, friend_requests, user_blocks,
                               user_profiles, users
                RESTART IDENTITY CASCADE
                """).update();
    }

    @AfterEach
    void tearDown() {
        if (activePauseGate != null) {
            activePauseGate.release();
        }
        if (activeRelease != null) {
            activeRelease.countDown();
        }
        coordinator.clearCurrentThread();
        if (executor != null) {
            executor.shutdownNow();
            try {
                if (!executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new AssertionError("Executor did not terminate cleanly");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted during executor shutdown", ex);
            }
        }
    }

    @Test
    void joinVsEdit_bothSerializationOrdersPreserveActiveMutationsAndImmutableExpiry() throws Exception {
        UUID host = createEligibleUser("je-host");
        UUID friend = createEligibleUser("je-friend");
        UUID friendshipId = befriend(host, friend);

        // Order A: Actual Join acquires pings FOR UPDATE first; actual Edit blocks on pings, then both commit cleanly.
        UUID pingOrderA = pingService.createPing(host, new CreatePingCommand(
                "Order A", PingCategory.COFFEE, "Old Loc", "Old Note",
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));
        Instant expectedExpiresA = T0.plus(Duration.ofMinutes(60));

        PauseGate joinPauseGate = new PauseGate("order-a-actual-join");
        activePauseGate = joinPauseGate;
        Future<Void> joinFirstFuture = executor.submit(() -> {
            coordinator.armPostLockGateForCurrentThread(joinPauseGate);
            try {
                pingService.joinPing(friend, pingOrderA);
                return null;
            } finally {
                coordinator.clearCurrentThread();
            }
        });
        joinPauseGate.awaitReached();

        Future<Void> editWaitingFuture = executor.submit(() -> {
            pingService.editPing(host, pingOrderA, new UpdatePingCommand(
                    true, "New Loc A", true, "New Note A"
            ));
            return null;
        });
        assertBlockedByPid(joinPauseGate.holderPid(), "pings", 1);

        joinPauseGate.release();
        joinFirstFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);
        editWaitingFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);

        Map<String, Object> rowA = jdbcClient.sql(
                "SELECT location_text, note, expires_at FROM pings WHERE id = :id"
        ).param("id", pingOrderA).query().singleRow();
        assertThat(rowA.get("location_text")).isEqualTo("New Loc A");
        assertThat(rowA.get("note")).isEqualTo("New Note A");
        assertThat(toInstant(rowA.get("expires_at"))).isEqualTo(expectedExpiresA);
        Map<String, Object> participantA = jdbcClient.sql(
                "SELECT status, friendship_id FROM ping_participants WHERE ping_id = :pingId AND user_id = :userId"
        ).param("pingId", pingOrderA).param("userId", friend).query().singleRow();
        assertThat(participantA.get("status")).isEqualTo("JOINED");
        assertThat(participantA.get("friendship_id")).isEqualTo(friendshipId);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingOrderA).query(Long.class).single()).isEqualTo(1L);

        // Order B: Actual Edit acquires pings FOR UPDATE first; actual Join blocks on pings, then both commit cleanly.
        UUID pingOrderB = pingService.createPing(host, new CreatePingCommand(
                "Order B", PingCategory.FOOD, "Old B", "Old Note B",
                PingAudienceType.ALL_FRIENDS, null, null, 60, 3
        ));
        PauseGate editPauseGate = new PauseGate("order-b-actual-edit");
        activePauseGate = editPauseGate;
        Future<Void> editFirstFuture = executor.submit(() -> {
            coordinator.armPostLockGateForCurrentThread(editPauseGate);
            try {
                pingService.editPing(host, pingOrderB, new UpdatePingCommand(
                        true, "Edited B", true, "Note B"
                ));
                return null;
            } finally {
                coordinator.clearCurrentThread();
            }
        });
        editPauseGate.awaitReached();

        Future<Void> joinWaitingFuture = executor.submit(() -> {
            pingService.joinPing(friend, pingOrderB);
            return null;
        });
        assertBlockedByPid(editPauseGate.holderPid(), "pings", 1);

        editPauseGate.release();
        editFirstFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);
        joinWaitingFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);

        Map<String, Object> rowB = jdbcClient.sql(
                "SELECT location_text, note, expires_at FROM pings WHERE id = :id"
        ).param("id", pingOrderB).query().singleRow();
        assertThat(rowB.get("location_text")).isEqualTo("Edited B");
        assertThat(rowB.get("note")).isEqualTo("Note B");
        assertThat(toInstant(rowB.get("expires_at"))).isEqualTo(expectedExpiresA);
        Map<String, Object> participantB = jdbcClient.sql(
                "SELECT status, friendship_id FROM ping_participants WHERE ping_id = :pingId AND user_id = :userId"
        ).param("pingId", pingOrderB).param("userId", friend).query().singleRow();
        assertThat(participantB.get("status")).isEqualTo("JOINED");
        assertThat(participantB.get("friendship_id")).isEqualTo(friendshipId);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingOrderB).query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void m3Cmd03_cancelWaitingAcrossExpiry_capturesPostLockClockAndRejectsWithPingNotActive() throws Exception {
        UUID host = createEligibleUser("cmd03-host");
        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Cancel Wait Expiry", PingCategory.HANGOUT, "Plaza", null,
                PingAudienceType.ALL_FRIENDS, null, null, 15, null
        ));
        // Protective Cancel must still enter lock and evaluate expiry even when host loses social eligibility
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", host)
                .update();

        Map<String, Object> beforeRow = jdbcClient.sql(
                "SELECT status, cancelled_at, updated_at, expires_at FROM pings WHERE id = :id"
        ).param("id", pingId).query().singleRow();
        Instant expiresAt = toInstant(beforeRow.get("expires_at"));
        Instant updatedAtBefore = toInstant(beforeRow.get("updated_at"));

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        activeRelease = releaseLock;
        AtomicInteger lockerPid = new AtomicInteger();

        Future<Void> lockHolder = executor.submit(() -> executeInWritableReadCommitted(() -> {
            lockerPid.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM pings WHERE id = :id FOR UPDATE")
                    .param("id", pingId)
                    .query(UUID.class)
                    .single();
            lockHeld.countDown();
            awaitLatch(releaseLock, "M3-CMD-03 lock release");
            return null;
        }));
        awaitLatch(lockHeld, "M3-CMD-03 pings FOR UPDATE held");

        Future<Void> cancelFuture = executor.submit(() -> {
            pingService.cancelPing(host, pingId);
            return null;
        });
        assertBlockedByPid(lockerPid.get(), "pings", 1);

        clock.setInstant(expiresAt);
        releaseLock.countDown();
        lockHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> {
            try {
                cancelFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException ex) {
                throw ex.getCause();
            }
        }).isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACTIVE);

        Map<String, Object> afterRow = jdbcClient.sql(
                "SELECT status, cancelled_at, updated_at, expires_at FROM pings WHERE id = :id"
        ).param("id", pingId).query().singleRow();
        assertThat(afterRow.get("status")).isEqualTo(PingStatus.ACTIVE.name());
        assertThat(afterRow.get("cancelled_at")).isNull();
        assertThat(toInstant(afterRow.get("updated_at"))).isEqualTo(updatedAtBefore);
        assertThat(toInstant(afterRow.get("expires_at"))).isEqualTo(expiresAt);
    }

    @Test
    void freshEligibilityAfterLockWait_enforcesErrorPrecedenceForCreateJoinAndProtectiveLeave() throws Exception {
        UUID host = createEligibleUser("sf-host");
        UUID recipient = createEligibleUser("sf-rec");
        UUID friendshipId = befriend(host, recipient);

        // 1. Selected Create waiting on friendships FOR SHARE when recipient loses eligibility
        CountDownLatch fLockHeld = new CountDownLatch(1);
        CountDownLatch releaseFLock = new CountDownLatch(1);
        activeRelease = releaseFLock;
        AtomicInteger fLockerPid = new AtomicInteger();

        Future<Void> fHolder = executor.submit(() -> executeInWritableReadCommitted(() -> {
            fLockerPid.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                    .param("id", friendshipId)
                    .query(UUID.class)
                    .single();
            fLockHeld.countDown();
            awaitLatch(releaseFLock, "selected create friendship release");
            return null;
        }));
        awaitLatch(fLockHeld, "friendship lock acquired for selected create");

        Future<UUID> createFuture = executor.submit(() -> pingService.createPing(host, new CreatePingCommand(
                "Selected Wait", PingCategory.STUDY, null, null,
                PingAudienceType.SELECTED_FRIENDS, List.of(recipient), null, 30, null
        )));
        assertBlockedByPid(fLockerPid.get(), "friendships", 1);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", recipient)
                .update();
        releaseFLock.countDown();
        fHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> unwrap(createFuture))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM pings").query(Long.class).single()).isZero();

        // Restore recipient eligibility and create an ALL_FRIENDS Ping
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .param("id", recipient)
                .update();
        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Join Wait", PingCategory.COFFEE, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));

        // 2. Join waiting on friendships FOR SHARE when actor loses eligibility -> ACTOR_NOT_ELIGIBLE
        CountDownLatch fLockHeld2 = new CountDownLatch(1);
        CountDownLatch releaseFLock2 = new CountDownLatch(1);
        activeRelease = releaseFLock2;
        Future<Void> fHolder2 = executor.submit(() -> executeInWritableReadCommitted(() -> {
            fLockerPid.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                    .param("id", friendshipId)
                    .query(UUID.class)
                    .single();
            fLockHeld2.countDown();
            awaitLatch(releaseFLock2, "join friendship release");
            return null;
        }));
        awaitLatch(fLockHeld2, "friendship lock acquired for join");

        Future<Void> joinFuture = executor.submit(() -> {
            pingService.joinPing(recipient, pingId);
            return null;
        });
        assertBlockedByPid(fLockerPid.get(), "friendships", 1);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", recipient)
                .update();
        releaseFLock2.countDown();
        fHolder2.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> unwrap(joinFuture))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingId).query(Long.class).single()).isZero();

        // Restore, join cleanly, then drop eligibility and verify protective Leave still works
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .param("id", recipient)
                .update();
        pingService.joinPing(recipient, pingId);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", recipient)
                .update();
        pingService.leavePing(recipient, pingId);
        assertThat(participantStatus(pingId, recipient)).isEqualTo("LEFT");
    }

    @Test
    void eligibilityLossAndRecovery_forParticipantAndHostPreservesCapacityAndVisibility() {
        UUID host = createEligibleUser("el-host");
        UUID b = createEligibleUser("el-b");
        UUID c = createEligibleUser("el-c");
        UUID d = createEligibleUser("el-d");
        befriend(host, b);
        befriend(host, c);
        befriend(host, d);

        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Cap 3", PingCategory.SPORTS, "Court", null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, 3
        ));
        pingService.joinPing(b, pingId);
        pingService.joinPing(c, pingId);

        // BM-37a: B loses verification -> hidden from visible list (2/3 visible), D still gets PING_FULL (3/3), B recovers without extra seat
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", b).update();
        PingParticipantsPage pageHiddenB = pingQueryService.getParticipants(c, pingId, PageRequest.of(0, 10));
        assertThat(pageHiddenB.visibleParticipantCount()).isEqualTo(2L);
        assertThatThrownBy(() -> pingService.joinPing(d, pingId))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_FULL);

        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .param("id", b)
                .update();
        assertThat(pingQueryService.getParticipants(c, pingId, PageRequest.of(0, 10)).visibleParticipantCount())
                .isEqualTo(3L);

        // BM-37b: B loses verification again -> protective Leave releases seat -> D joins (3/3)
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", b).update();
        pingService.leavePing(b, pingId);
        pingService.joinPing(d, pingId);

        // BM-41: Host loses eligibility -> Feed excludes, Detail/Participants fail closed, protective Leave still works, recovery restores active reads
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", host).update();
        List<PingFeedItem> cFeed = pingQueryService.getActiveFeed(c, PageRequest.of(0, 10)).getContent();
        assertThat(cFeed).isEmpty();
        assertThatThrownBy(() -> pingQueryService.getPingDetail(c, pingId))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
        assertThatThrownBy(() -> pingQueryService.getParticipants(host, pingId, PageRequest.of(0, 10)))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE);

        pingService.leavePing(d, pingId);
        assertThat(participantStatus(pingId, d)).isEqualTo("LEFT");

        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .param("id", host)
                .update();
        PingDetail restoredDetail = pingQueryService.getPingDetail(c, pingId);
        assertThat(restoredDetail.effectiveStatus()).isEqualTo(PingEffectiveStatus.ACTIVE);
        assertThat(restoredDetail.visibleParticipantCount()).isEqualTo(2L);
    }

    @Test
    void sequentialLockWaitsAndBackwardClock_preservePerLockTimeoutAndDerivedLifecycle() throws Exception {
        UUID host = createEligibleUser("sq-host");
        UUID friend = createEligibleUser("sq-friend");
        UUID friendshipId = befriend(host, friend);
        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Sequential Locks", PingCategory.OTHER, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 15, null
        ));
        Instant expiresAt = T0.plus(Duration.ofMinutes(15));

        CountDownLatch pingLocked = new CountDownLatch(1);
        CountDownLatch releasePing = new CountDownLatch(1);
        CountDownLatch friendshipLocked = new CountDownLatch(1);
        CountDownLatch releaseFriendship = new CountDownLatch(1);
        activeRelease = releasePing;
        AtomicInteger blockerPid1 = new AtomicInteger();
        AtomicInteger blockerPid2 = new AtomicInteger();

        Future<Void> fHolder = executor.submit(() -> executeInWritableReadCommitted(() -> {
            blockerPid2.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                    .param("id", friendshipId)
                    .query(UUID.class)
                    .single();
            friendshipLocked.countDown();
            awaitLatch(releaseFriendship, "sequential friendship lock release");
            return null;
        }));
        awaitLatch(friendshipLocked, "friendship lock acquired");

        Future<Void> pHolder = executor.submit(() -> executeInWritableReadCommitted(() -> {
            blockerPid1.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM pings WHERE id = :id FOR UPDATE")
                    .param("id", pingId)
                    .query(UUID.class)
                    .single();
            pingLocked.countDown();
            awaitLatch(releasePing, "sequential ping lock release");
            return null;
        }));
        awaitLatch(pingLocked, "ping lock acquired");

        Future<Void> joinFuture = executor.submit(() -> {
            pingService.joinPing(friend, pingId);
            return null;
        });
        assertBlockedByPid(blockerPid1.get(), "pings", 1);
        releasePing.countDown();
        pHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);

        activeRelease = releaseFriendship;
        assertBlockedByPid(blockerPid2.get(), "friendships", 1);
        releaseFriendship.countDown();
        fHolder.get(WAIT_SECONDS, TimeUnit.SECONDS);
        joinFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(participantStatus(pingId, friend)).isEqualTo("JOINED");

        // Backward Clock: expired Ping becomes effectively ACTIVE again if wall clock moves back while persisted ACTIVE
        clock.setInstant(expiresAt.plusSeconds(10));
        assertThat(pingQueryService.getPingDetail(host, pingId).effectiveStatus())
                .isEqualTo(PingEffectiveStatus.EXPIRED);
        clock.setInstant(expiresAt.minusSeconds(10));
        assertThat(pingQueryService.getPingDetail(host, pingId).effectiveStatus())
                .isEqualTo(PingEffectiveStatus.ACTIVE);

        // CANCELLED remains terminal permanently even under backward clock
        pingService.cancelPing(host, pingId);
        clock.setInstant(T0.minusSeconds(30));
        assertThat(pingQueryService.getPingDetail(host, pingId).effectiveStatus())
                .isEqualTo(PingEffectiveStatus.CANCELLED);
    }

    @Test
    void eligibilityRaceExtensions_coverCreatorHostAndProtectiveLeaveDuringLockWaits() throws Exception {
        UUID host = createEligibleUser("er-host");
        UUID friend = createEligibleUser("er-friend");
        UUID backupFriend = createEligibleUser("er-backup");
        UUID friendshipId = befriend(host, friend);
        befriend(host, backupFriend);

        // 4.1 Selected creator eligibility loss while waiting on friendships FOR SHARE -> ACTOR_NOT_ELIGIBLE
        CountDownLatch lock1Held = new CountDownLatch(1);
        CountDownLatch release1 = new CountDownLatch(1);
        activeRelease = release1;
        AtomicInteger pid1 = new AtomicInteger();

        Future<Void> holder1 = executor.submit(() -> executeInWritableReadCommitted(() -> {
            pid1.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                    .param("id", friendshipId)
                    .query(UUID.class)
                    .single();
            lock1Held.countDown();
            awaitLatch(release1, "4.1 creator eligibility lock release");
            return null;
        }));
        awaitLatch(lock1Held, "4.1 friendship lock acquired");

        Future<UUID> selectedCreateFuture = executor.submit(() -> pingService.createPing(host, new CreatePingCommand(
                "Creator Loss", PingCategory.COFFEE, null, null,
                PingAudienceType.SELECTED_FRIENDS, List.of(friend), null, 30, null
        )));
        assertBlockedByPid(pid1.get(), "friendships", 1);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", host).update();
        release1.countDown();
        holder1.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> unwrap(selectedCreateFuture))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM pings").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_recipients").query(Long.class).single()).isZero();

        // Restore host and create ALL_FRIENDS capacity-2 Ping
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .param("id", host)
                .update();
        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Host & Leave Race", PingCategory.FOOD, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, 2
        ));

        // 4.2 Join host eligibility loss while Join waits on friendships FOR SHARE -> PING_NOT_ACCESSIBLE
        CountDownLatch lock2Held = new CountDownLatch(1);
        CountDownLatch release2 = new CountDownLatch(1);
        activeRelease = release2;
        AtomicInteger pid2 = new AtomicInteger();

        Future<Void> holder2 = executor.submit(() -> executeInWritableReadCommitted(() -> {
            pid2.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                    .param("id", friendshipId)
                    .query(UUID.class)
                    .single();
            lock2Held.countDown();
            awaitLatch(release2, "4.2 host eligibility lock release");
            return null;
        }));
        awaitLatch(lock2Held, "4.2 friendship lock acquired");

        Future<Void> joinWaitFuture = executor.submit(() -> {
            pingService.joinPing(friend, pingId);
            return null;
        });
        assertBlockedByPid(pid2.get(), "friendships", 1);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", host).update();
        release2.countDown();
        holder2.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThatThrownBy(() -> unwrap(joinWaitFuture))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingId).query(Long.class).single()).isZero();

        // Restore host, join friend cleanly (2/2 full)
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .param("id", host)
                .update();
        pingService.joinPing(friend, pingId);

        // 4.3 Protective Leave actor eligibility loss while waiting on friendships FOR SHARE -> succeeds LEFT & releases seat
        CountDownLatch lock3Held = new CountDownLatch(1);
        CountDownLatch release3 = new CountDownLatch(1);
        activeRelease = release3;
        AtomicInteger pid3 = new AtomicInteger();

        Future<Void> holder3 = executor.submit(() -> executeInWritableReadCommitted(() -> {
            pid3.set(currentBackendPid());
            jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR NO KEY UPDATE")
                    .param("id", friendshipId)
                    .query(UUID.class)
                    .single();
            lock3Held.countDown();
            awaitLatch(release3, "4.3 protective leave lock release");
            return null;
        }));
        awaitLatch(lock3Held, "4.3 friendship lock acquired");

        Future<Void> leaveWaitFuture = executor.submit(() -> {
            pingService.leavePing(friend, pingId);
            return null;
        });
        assertBlockedByPid(pid3.get(), "friendships", 1);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", friend).update();
        release3.countDown();
        holder3.get(WAIT_SECONDS, TimeUnit.SECONDS);
        leaveWaitFuture.get(WAIT_SECONDS, TimeUnit.SECONDS);

        Map<String, Object> leftRow = jdbcClient.sql(
                "SELECT status, friendship_id FROM ping_participants WHERE ping_id = :pingId AND user_id = :userId"
        ).param("pingId", pingId).param("userId", friend).query().singleRow();
        assertThat(leftRow.get("status")).isEqualTo("LEFT");
        assertThat(leftRow.get("friendship_id")).isEqualTo(friendshipId);

        // Freed seat allows backupFriend to join (2/2)
        pingService.joinPing(backupFriend, pingId);
        assertThat(participantStatus(pingId, backupFriend)).isEqualTo("JOINED");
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

    private <T> T executeInWritableReadCommitted(java.util.concurrent.Callable<T> action) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(false);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template.execute(status -> {
            try {
                return action.call();
            } catch (RuntimeException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
    }

    private int currentBackendPid() {
        return jdbcClient.sql("SELECT pg_backend_pid()").query(Integer.class).single();
    }

    private String participantStatus(UUID pingId, UUID userId) {
        return jdbcClient.sql("""
                SELECT status FROM ping_participants
                WHERE ping_id = :pingId AND user_id = :userId
                """)
                .param("pingId", pingId)
                .param("userId", userId)
                .query(String.class)
                .single();
    }

    private static Instant toInstant(Object dbTimestamp) {
        if (dbTimestamp instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (dbTimestamp instanceof java.sql.Timestamp ts) {
            return ts.toInstant();
        }
        throw new IllegalStateException("Unexpected timestamp type: " + dbTimestamp);
    }

    private static <T> T unwrap(Future<T> future) throws Throwable {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException ex) {
            throw ex.getCause();
        }
    }

    private static void awaitLatch(CountDownLatch latch, String description) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for " + description);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting for " + description, ex);
        }
    }

    private UUID createEligibleUser(String prefix) {
        UUID userId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(T0.minusSeconds(3600), ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, display_name, email_verified_at, created_at, updated_at)
                VALUES (:id, :email, 'hash', :displayName, :now, :now, :now)
                """)
                .param("id", userId)
                .param("email", prefix + "-" + userId + "@ping.test")
                .param("displayName", "Display " + prefix)
                .param("now", now)
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username, friend_list_visibility, created_at, updated_at)
                VALUES (:id, :username, 'FRIENDS_ONLY', :now, :now)
                """)
                .param("id", userId)
                .param("username", ("u_" + prefix.replace('-', '_') + "_" + userId.toString().substring(0, 6)).toLowerCase())
                .param("now", now)
                .update();
        return userId;
    }

    private UUID befriend(UUID a, UUID b) {
        UUID requestId = friendRequestService.send(a, b);
        return friendRequestService.accept(b, requestId);
    }
}
