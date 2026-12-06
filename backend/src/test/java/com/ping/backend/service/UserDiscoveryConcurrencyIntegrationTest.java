package com.ping.backend.service;

import com.ping.backend.repository.UserRepository;
import com.ping.backend.repository.UserSearchCriteria;
import com.ping.backend.repository.impl.UserDiscoveryQueriesImpl;
import com.ping.backend.service.model.DiscoveryResult;
import com.ping.backend.service.model.RelationshipContext;
import com.ping.backend.validation.UserDiscoveryPageableValidator;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=8",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Execution(ExecutionMode.SAME_THREAD)
class UserDiscoveryConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant CREATED_AT =
            Instant.parse("2026-12-04T03:00:00.123456Z");
    private static final int WAIT_SECONDS = 15;

    @Autowired
    private UserDiscoveryService discoveryService;
    @Autowired
    private FriendRequestService requestService;
    @Autowired
    private FriendManagementService managementService;
    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private EntityManager entityManager;
    @MockitoSpyBean
    private UserRepository userRepository;

    private final List<UUID> createdUserIds = new ArrayList<>();
    private final List<CountDownLatch> releaseSignals = new ArrayList<>();
    private ExecutorService executor;
    private UserDiscoveryQueriesImpl productionDiscoveryQueries;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(2);
        productionDiscoveryQueries = new UserDiscoveryQueriesImpl(
                entityManager,
                new UserDiscoveryPageableValidator()
        );
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        releaseSignals.forEach(CountDownLatch::countDown);
        releaseSignals.clear();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS))
                .isTrue();
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void serviceOwnedTransactionUsesActualReadOnlyRepeatableReadSettings() {
        UUID viewerId = createEligibleUser("owned_tx_viewer", "Viewer");
        createEligibleUser("owned_tx_target", "Owned Transaction Target");
        AtomicBoolean springReadOnly = new AtomicBoolean();
        AtomicReference<Integer> springIsolation = new AtomicReference<>();
        AtomicReference<String> databaseReadOnly = new AtomicReference<>();
        AtomicReference<String> databaseIsolation = new AtomicReference<>();
        doAnswer(invocation -> {
            springReadOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            springIsolation.set(TransactionSynchronizationManager
                    .getCurrentTransactionIsolationLevel());
            databaseReadOnly.set(currentSetting("transaction_read_only"));
            databaseIsolation.set(currentSetting("transaction_isolation"));
            return productionDiscoveryQueries.searchCandidates(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    invocation.getArgument(2)
            );
        }).when(userRepository).searchCandidates(
                eq(viewerId),
                any(UserSearchCriteria.class),
                any(Pageable.class)
        );

        assertThat(discoveryService.searchUsers(
                viewerId,
                "Owned Transaction Target",
                PageRequest.of(0, 10)
        )).hasSize(1);

        assertThat(springReadOnly).isTrue();
        assertThat(springIsolation).hasValue(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        assertThat(databaseReadOnly).hasValue("on");
        assertThat(databaseIsolation).hasValue("repeatable read");
    }

    @Test
    void concurrentAcceptKeepsRunningDiscoveryOnOriginalSnapshot() {
        UUID viewerId = createEligibleUser("snapshot_accept_viewer", "Viewer");
        UUID candidateId = createEligibleUser(
                "snapshot_accept_target",
                "Snapshot Accept Target"
        );
        UUID requestId = requestService.send(viewerId, candidateId);
        SelectionGate gate = coordinateSelection(viewerId);

        Future<Slice<DiscoveryResult>> running = executor.submit(() ->
                discoveryService.searchUsers(
                        viewerId,
                        "@snapshot_accept_target",
                        PageRequest.of(0, 10)
                )
        );
        awaitLatch(gate.selected(), "candidate selection");
        requestService.accept(candidateId, requestId);
        gate.release().countDown();

        assertThat(await(running).getContent())
                .singleElement()
                .extracting(DiscoveryResult::relationshipContext)
                .isEqualTo(RelationshipContext.OUTGOING_PENDING);
        assertThat(discoveryService.searchUsers(
                viewerId,
                "@snapshot_accept_target",
                PageRequest.of(0, 10)
        ).getContent()).singleElement()
                .extracting(DiscoveryResult::relationshipContext)
                .isEqualTo(RelationshipContext.FRIEND);
    }

    @Test
    void concurrentBlockKeepsRunningDiscoveryInternallyConsistent() {
        UUID viewerId = createEligibleUser("snapshot_block_viewer", "Viewer");
        UUID candidateId = createEligibleUser(
                "snapshot_block_target",
                "Snapshot Block Target"
        );
        UUID requestId = requestService.send(viewerId, candidateId);
        requestService.accept(candidateId, requestId);
        SelectionGate gate = coordinateSelection(viewerId);

        Future<Slice<DiscoveryResult>> running = executor.submit(() ->
                discoveryService.searchUsers(
                        viewerId,
                        "@snapshot_block_target",
                        PageRequest.of(0, 10)
                )
        );
        awaitLatch(gate.selected(), "candidate selection");
        managementService.block(viewerId, candidateId);
        gate.release().countDown();

        assertThat(await(running).getContent())
                .singleElement()
                .extracting(DiscoveryResult::relationshipContext)
                .isEqualTo(RelationshipContext.FRIEND);
        assertThat(discoveryService.searchUsers(
                viewerId,
                "@snapshot_block_target",
                PageRequest.of(0, 10)
        )).isEmpty();
    }

    private SelectionGate coordinateSelection(UUID viewerId) {
        CountDownLatch selected = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        releaseSignals.add(release);
        AtomicInteger pauses = new AtomicInteger();
        doAnswer(invocation -> {
            Object result = productionDiscoveryQueries.searchCandidates(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    invocation.getArgument(2)
            );
            if (pauses.compareAndSet(0, 1)) {
                selected.countDown();
                awaitLatch(release, "discovery reader release");
            }
            return result;
        }).when(userRepository).searchCandidates(
                eq(viewerId),
                any(UserSearchCriteria.class),
                any(Pageable.class)
        );
        return new SelectionGate(selected, release);
    }

    private UUID createEligibleUser(String username, String displayName) {
        UUID userId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    email_verified_at, created_at, updated_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :verifiedAt, :createdAt, :updatedAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "synthetic-password-hash")
                .param("displayName", displayName)
                .param("verifiedAt", dbTime(CREATED_AT), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("createdAt", dbTime(CREATED_AT))
                .param("updatedAt", dbTime(CREATED_AT))
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (
                    user_id, username, created_at, updated_at
                ) VALUES (:userId, :username, :createdAt, :updatedAt)
                """)
                .param("userId", userId)
                .param("username", username)
                .param("createdAt", dbTime(CREATED_AT))
                .param("updatedAt", dbTime(CREATED_AT))
                .update();
        createdUserIds.add(userId);
        return userId;
    }

    private String currentSetting(String name) {
        return jdbcClient.sql("SELECT current_setting(:name)")
                .param("name", name)
                .query(String.class)
                .single();
    }

    private <T> T await(Future<T> future) {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Worker interrupted", exception);
        } catch (ExecutionException | TimeoutException exception) {
            future.cancel(true);
            throw new AssertionError("Worker failed or timed out", exception);
        }
    }

    private void awaitLatch(CountDownLatch latch, String description) {
        try {
            assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as(description)
                    .isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(description, exception);
        }
    }

    private static OffsetDateTime dbTime(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private record SelectionGate(
            CountDownLatch selected,
            CountDownLatch release
    ) {
    }
}
