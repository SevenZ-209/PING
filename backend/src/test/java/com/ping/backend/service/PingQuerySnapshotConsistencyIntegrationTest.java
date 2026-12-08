package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.PingFeedItem;
import com.ping.backend.service.model.PingParticipantsPage;
import com.ping.backend.service.model.PingUserSummary;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(PingQuerySnapshotConsistencyIntegrationTest.SnapshotTestConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class PingQuerySnapshotConsistencyIntegrationTest {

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
    static class SnapshotTestConfiguration {

        @Bean
        @Primary
        MutableClock snapshotTestClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }

        @Bean
        SnapshotCoordinator snapshotCoordinator() {
            return new SnapshotCoordinator();
        }

        @Bean
        @Primary
        PingOperationTime coordinatedOperationTime(
                MutableClock clock,
                SnapshotCoordinator coordinator
        ) {
            return new PingOperationTime(clock) {
                @Override
                public Instant captureNow() {
                    coordinator.onOperationTimeCapture();
                    return super.captureNow();
                }
            };
        }
    }

    static final class SnapshotCoordinator {

        private final ThreadLocal<PauseGate> gateHolder = new ThreadLocal<>();
        private final AtomicBoolean capturedTxActive = new AtomicBoolean(false);
        private final AtomicBoolean capturedReadOnly = new AtomicBoolean(false);
        private final AtomicReference<Integer> capturedIsolation = new AtomicReference<>();

        void armGateForCurrentThread(PauseGate gate) {
            gateHolder.set(gate);
        }

        void clearCurrentThread() {
            gateHolder.remove();
        }

        void resetObservations() {
            capturedTxActive.set(false);
            capturedReadOnly.set(false);
            capturedIsolation.set(null);
        }

        void onOperationTimeCapture() {
            PauseGate gate = gateHolder.get();
            if (gate != null) {
                capturedTxActive.set(TransactionSynchronizationManager.isActualTransactionActive());
                capturedReadOnly.set(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                capturedIsolation.set(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
                gateHolder.remove();
                gate.hitAndWait();
            }
        }
    }

    static final class PauseGate {

        private final String label;
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        PauseGate(String label) {
            this.label = label;
        }

        void hitAndWait() {
            reached.countDown();
            awaitLatch(release, label + " release");
        }

        void awaitReached() {
            awaitLatch(reached, label + " reached");
        }

        void release() {
            release.countDown();
        }
    }

    @Autowired
    private PingQueryService pingQueryService;

    @Autowired
    private PingService pingService;

    @Autowired
    private FriendRequestService friendRequestService;

    @Autowired
    private FriendManagementService friendManagementService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock clock;

    @Autowired
    private SnapshotCoordinator coordinator;

    private ExecutorService executor;
    private PauseGate activeGate;

    @BeforeEach
    void setUp() {
        clock.setInstant(T0);
        coordinator.resetObservations();
        executor = Executors.newSingleThreadExecutor();
        jdbcClient.sql("""
                TRUNCATE TABLE ping_participants, ping_recipients, pings,
                               friendships, friend_requests, user_blocks,
                               user_profiles, users
                RESTART IDENTITY CASCADE
                """).update();
    }

    @AfterEach
    void tearDown() {
        if (activeGate != null) {
            activeGate.release();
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
                throw new AssertionError("Interrupted while shutting down executor", ex);
            }
        }
    }

    @Test
    void midReadUnfriend_preservesRepeatableReadSnapshotForInFlightFeedAndReflectsOnNextRead() throws Exception {
        UUID host = createEligibleUser("snaphost");
        UUID viewer = createEligibleUser("snapviewer");
        befriend(host, viewer);

        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Snapshot Feed", PingCategory.COFFEE, "Cafe", null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));

        activeGate = new PauseGate("feed-repeatable-read");
        Future<Slice<PingFeedItem>> inFlight = executor.submit(() -> {
            coordinator.armGateForCurrentThread(activeGate);
            try {
                return pingQueryService.getActiveFeed(viewer, PageRequest.of(0, 10));
            } finally {
                coordinator.clearCurrentThread();
            }
        });

        activeGate.awaitReached();
        assertThat(coordinator.capturedTxActive.get()).isTrue();
        assertThat(coordinator.capturedReadOnly.get()).isTrue();
        assertThat(coordinator.capturedIsolation.get())
                .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        // Concurrent committed unfriend while original REPEATABLE_READ snapshot is open
        friendManagementService.unfriend(host, viewer);

        activeGate.release();
        Slice<PingFeedItem> snapshotFeed = inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(snapshotFeed.getContent())
                .extracting(PingFeedItem::pingId)
                .containsExactly(pingId);

        // New independent query sees the committed revocation
        Slice<PingFeedItem> subsequentFeed = pingQueryService.getActiveFeed(viewer, PageRequest.of(0, 10));
        assertThat(subsequentFeed.getContent()).isEmpty();
    }

    @Test
    void midReadIdentityVisibilityChange_preservesCountListConsistencyInsideSnapshot() throws Exception {
        UUID host = createEligibleUser("visghost");
        UUID viewer = createEligibleUser("visgviewer");
        UUID participant = createEligibleUser("visgpart");
        befriend(host, viewer);
        befriend(host, participant);

        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Snapshot Participants", PingCategory.FOOD, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));
        pingService.joinPing(participant, pingId);

        activeGate = new PauseGate("participants-repeatable-read");
        Future<PingParticipantsPage> inFlight = executor.submit(() -> {
            coordinator.armGateForCurrentThread(activeGate);
            try {
                return pingQueryService.getParticipants(viewer, pingId, PageRequest.of(0, 10));
            } finally {
                coordinator.clearCurrentThread();
            }
        });

        activeGate.awaitReached();

        // Hide participant via independent committed transaction (verification loss + co-participant block)
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", participant)
                .update();
        friendManagementService.block(viewer, participant);

        activeGate.release();
        PingParticipantsPage snapshotPage = inFlight.get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertThat(snapshotPage.visibleParticipantCount()).isEqualTo(2L);
        assertThat(snapshotPage.participants().getContent()).containsExactly(
                new PingUserSummary(participant, "visgpart", "Display visgpart")
        );

        // New independent query observes the committed visibility change consistently
        PingParticipantsPage subsequentPage = pingQueryService.getParticipants(viewer, pingId, PageRequest.of(0, 10));
        assertThat(subsequentPage.visibleParticipantCount()).isEqualTo(1L);
        assertThat(subsequentPage.participants().getContent()).isEmpty();
    }

    @Test
    void incompatibleOuterTransaction_isRejectedBySpringProxy() {
        UUID actor = createEligibleUser("txactor");

        TransactionTemplate readCommittedReadOnly = new TransactionTemplate(transactionManager);
        readCommittedReadOnly.setReadOnly(true);
        readCommittedReadOnly.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        assertThatThrownBy(() -> readCommittedReadOnly.executeWithoutResult(
                status -> pingQueryService.getActiveFeed(actor, PageRequest.of(0, 10))
        )).isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate unspecifiedIsolationReadOnly = new TransactionTemplate(transactionManager);
        unspecifiedIsolationReadOnly.setReadOnly(true);

        assertThatThrownBy(() -> unspecifiedIsolationReadOnly.executeWithoutResult(
                status -> pingQueryService.getActiveFeed(actor, PageRequest.of(0, 10))
        )).isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate writableRepeatableRead = new TransactionTemplate(transactionManager);
        writableRepeatableRead.setReadOnly(false);
        writableRepeatableRead.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        assertThatThrownBy(() -> writableRepeatableRead.executeWithoutResult(
                status -> pingQueryService.getPingDetail(actor, UUID.randomUUID())
        )).isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate compatibleRepeatableReadOnly = new TransactionTemplate(transactionManager);
        compatibleRepeatableReadOnly.setReadOnly(true);
        compatibleRepeatableReadOnly.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        Slice<PingFeedItem> compatibleResult = compatibleRepeatableReadOnly.execute(
                status -> pingQueryService.getActiveFeed(actor, PageRequest.of(0, 10))
        );
        assertThat(compatibleResult).isNotNull();
        assertThat(compatibleResult.getContent()).isEmpty();

        assertThatThrownBy(() -> pingQueryService.getPingDetail(actor, UUID.randomUUID()))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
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
                .param("email", prefix + "@ping.test")
                .param("displayName", "Display " + prefix)
                .param("now", now)
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username, friend_list_visibility, created_at, updated_at)
                VALUES (:id, :username, 'FRIENDS_ONLY', :now, :now)
                """)
                .param("id", userId)
                .param("username", prefix)
                .param("now", now)
                .update();
        return userId;
    }

    private void befriend(UUID a, UUID b) {
        UUID requestId = friendRequestService.send(a, b);
        friendRequestService.accept(b, requestId);
    }
}
