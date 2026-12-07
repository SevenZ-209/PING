package com.ping.backend.service;

import com.ping.backend.entity.FriendRequestStatus;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.PendingFriendRequestCandidate;
import com.ping.backend.repository.impl.FriendRequestQueriesImpl;
import com.ping.backend.service.model.FriendRequestSummary;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "spring.datasource.hikari.maximum-pool-size=8",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Execution(ExecutionMode.SAME_THREAD)
class FriendRequestQueryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant BASE_TIME = Instant.parse(
            "2026-12-07T01:00:00.123456Z"
    );
    private static final int WAIT_SECONDS = 15;

    @Autowired
    private FriendRequestQueryService queryService;

    @Autowired
    private FriendRequestService friendRequestService;

    @Autowired
    private FriendManagementService friendManagementService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoSpyBean
    private FriendRequestRepository friendRequestRepository;

    private final List<UUID> createdUserIds = new ArrayList<>();
    private final List<CountDownLatch> releaseSignals = new ArrayList<>();
    private ExecutorService executor;
    private FriendRequestQueriesImpl productionFriendRequestQueries;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(2);
        productionFriendRequestQueries = new FriendRequestQueriesImpl(
                entityManager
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
    void actorEligibility_requiresExistingVerifiedOnboardedActor() {
        UUID missingId = UUID.randomUUID();
        UUID unverifiedId = createUser(false, true, "Unverified", "unver");
        UUID nonOnboardedId = createUser(true, false, "NoProfile", null);

        assertIneligible(() -> queryService.getIncomingRequests(
                missingId, PageRequest.of(0, 10)
        ));
        assertIneligible(() -> queryService.getOutgoingRequests(
                unverifiedId, PageRequest.of(0, 10)
        ));
        assertIneligible(() -> queryService.getIncomingRequests(
                nonOnboardedId, PageRequest.of(0, 10)
        ));
    }

    @Test
    void incomingAndOutgoing_enforceDirectionEligibilityStatesAndBlocksBeforePagination() {
        UUID actorId = createUser(true, true, "Actor", "query_actor");
        UUID senderOlderId = createUser(true, true, "Sender Older", "s_old");
        UUID senderNewerId = createUser(true, true, "Sender Newer", "s_new");
        UUID recipientId = createUser(true, true, "Recipient", "out_target");
        UUID unverifiedSenderId = createUser(false, true, "Unver", "unver_s");
        UUID profilelessSenderId = createUser(true, false, "NoProf", null);
        UUID actorBlockedSenderId = createUser(true, true, "Blocked1", "blk_1");
        UUID senderBlockedActorId = createUser(true, true, "Blocked2", "blk_2");
        UUID thirdPartyId = createUser(true, true, "Third", "third_p");
        UUID unrelatedSenderId = createUser(true, true, "Other1", "other_1");
        UUID unrelatedRecipientId = createUser(true, true, "Other2", "other_2");
        setAvatar(senderNewerId, "avatars/private");

        UUID olderIncomingId = insertRequest(
                uuid(10),
                senderOlderId,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME,
                null
        );
        UUID newerIncomingId = insertRequest(
                uuid(11),
                senderNewerId,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(10),
                null
        );
        UUID outgoingId = insertRequest(
                uuid(12),
                actorId,
                recipientId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(15),
                null
        );
        insertRequest(
                uuid(13),
                unverifiedSenderId,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(20),
                null
        );
        insertRequest(
                uuid(14),
                profilelessSenderId,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(21),
                null
        );
        UUID inconsistentBlockedRequestId = insertRequest(
                uuid(15),
                actorBlockedSenderId,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(22),
                null
        );
        insertRequest(
                uuid(16),
                senderBlockedActorId,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(23),
                null
        );
        insertRequest(
                uuid(17),
                unrelatedSenderId,
                unrelatedRecipientId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(24),
                null
        );
        for (FriendRequestStatus terminal : List.of(
                FriendRequestStatus.ACCEPTED,
                FriendRequestStatus.DECLINED,
                FriendRequestStatus.CANCELLED,
                FriendRequestStatus.BLOCKED
        )) {
            UUID terminalCounterpart = createUser(
                    true,
                    true,
                    "Terminal " + terminal,
                    "term_" + terminal.name().toLowerCase()
            );
            insertRequest(
                    UUID.randomUUID(),
                    terminalCounterpart,
                    actorId,
                    terminal,
                    BASE_TIME.plusSeconds(30),
                    BASE_TIME.plusSeconds(31)
            );
            insertRequest(
                    UUID.randomUUID(),
                    actorId,
                    terminalCounterpart,
                    terminal,
                    BASE_TIME.plusSeconds(32),
                    BASE_TIME.plusSeconds(33)
            );
        }

        insertBlock(actorId, actorBlockedSenderId);
        insertBlock(senderBlockedActorId, actorId);
        insertBlock(thirdPartyId, senderNewerId);

        Slice<FriendRequestSummary> incoming = queryService.getIncomingRequests(
                actorId,
                PageRequest.of(0, 2)
        );
        Slice<FriendRequestSummary> outgoing = queryService.getOutgoingRequests(
                actorId,
                PageRequest.of(0, 10)
        );

        assertThat(incoming.getContent()).containsExactly(
                new FriendRequestSummary(
                        newerIncomingId,
                        senderNewerId,
                        "s_new",
                        "Sender Newer",
                        BASE_TIME.plusSeconds(10)
                ),
                new FriendRequestSummary(
                        olderIncomingId,
                        senderOlderId,
                        "s_old",
                        "Sender Older",
                        BASE_TIME
                )
        );
        assertThat(incoming.hasNext()).isFalse();
        assertThat(outgoing.getContent()).containsExactly(
                new FriendRequestSummary(
                        outgoingId,
                        recipientId,
                        "out_target",
                        "Recipient",
                        BASE_TIME.plusSeconds(15)
                )
        );
        assertThat(outgoing.hasNext()).isFalse();
        assertThat(requestStatus(inconsistentBlockedRequestId))
                .isEqualTo("PENDING");
    }

    @Test
    void pagination_ordersDeterministicallyComputesHasNextAndHandlesEmptyPages() {
        UUID actorId = createUser(true, true, "Actor", "page_actor");
        UUID firstSender = createUser(true, true, "First", "p_first");
        UUID secondSender = createUser(true, true, "Second", "p_second");
        UUID thirdSender = createUser(true, true, "Third", "p_third");

        UUID newestId = insertRequest(
                uuid(300),
                firstSender,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME.plusSeconds(5),
                null
        );
        UUID tieFirstId = insertRequest(
                uuid(100),
                secondSender,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME,
                null
        );
        UUID tieSecondId = insertRequest(
                uuid(200),
                thirdSender,
                actorId,
                FriendRequestStatus.PENDING,
                BASE_TIME,
                null
        );

        Slice<FriendRequestSummary> page0 = queryService.getIncomingRequests(
                actorId,
                PageRequest.of(0, 2)
        );
        Slice<FriendRequestSummary> page1 = queryService.getIncomingRequests(
                actorId,
                PageRequest.of(1, 2)
        );
        Slice<FriendRequestSummary> page2 = queryService.getIncomingRequests(
                actorId,
                PageRequest.of(2, 2)
        );

        assertThat(page0.getContent())
                .extracting(FriendRequestSummary::requestId)
                .containsExactly(newestId, tieFirstId);
        assertThat(page0.hasNext()).isTrue();
        assertThat(page1.getContent())
                .extracting(FriendRequestSummary::requestId)
                .containsExactly(tieSecondId);
        assertThat(page1.hasNext()).isFalse();
        assertThat(page2.getContent()).isEmpty();
        assertThat(page2.hasNext()).isFalse();
    }

    @Test
    void queryEfficiency_statementCountsRemainBoundedAcrossPageSizesAndEmptyPages() {
        UUID actorId = createUser(true, true, "Actor", "count_actor");
        UUID emptyActorId = createUser(true, true, "Empty", "empty_actor");
        for (int index = 0; index < 6; index++) {
            UUID senderId = createUser(
                    true,
                    true,
                    "Sender " + index,
                    "count_sender_" + index
            );
            insertRequest(
                    uuid(500 + index),
                    senderId,
                    actorId,
                    FriendRequestStatus.PENDING,
                    BASE_TIME.plusSeconds(index),
                    null
            );
        }

        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();

        statistics.clear();
        Slice<FriendRequestSummary> smallPage = queryService.getIncomingRequests(
                actorId,
                PageRequest.of(0, 1)
        );
        long smallPageStatements = statistics.getPrepareStatementCount();

        statistics.clear();
        Slice<FriendRequestSummary> largePage = queryService.getIncomingRequests(
                actorId,
                PageRequest.of(0, 6)
        );
        long largePageStatements = statistics.getPrepareStatementCount();

        statistics.clear();
        Slice<FriendRequestSummary> emptyPage = queryService.getIncomingRequests(
                emptyActorId,
                PageRequest.of(0, 10)
        );
        long emptyPageStatements = statistics.getPrepareStatementCount();

        assertThat(smallPage.getContent()).hasSize(1);
        assertThat(smallPage.hasNext()).isTrue();
        assertThat(largePage.getContent()).hasSize(6);
        assertThat(largePage.hasNext()).isFalse();
        assertThat(emptyPage.getContent()).isEmpty();
        assertThat(smallPageStatements).isEqualTo(5L);
        assertThat(largePageStatements).isEqualTo(5L);
        assertThat(emptyPageStatements).isEqualTo(3L);
    }

    @Test
    void transactionSettings_useReadOnlyRepeatableReadAndRejectIncompatibleCaller() {
        UUID actorId = createUser(true, true, "Actor", "tx_actor");
        AtomicBoolean springReadOnly = new AtomicBoolean();
        AtomicReference<Integer> springIsolation = new AtomicReference<>();
        AtomicReference<String> dbReadOnly = new AtomicReference<>();
        AtomicReference<String> dbIsolation = new AtomicReference<>();

        doAnswer(invocation -> {
            springReadOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            springIsolation.set(TransactionSynchronizationManager
                    .getCurrentTransactionIsolationLevel());
            dbReadOnly.set(currentSetting("transaction_read_only"));
            dbIsolation.set(currentSetting("transaction_isolation"));
            return productionFriendRequestQueries.findVisibleIncomingPending(
                    invocation.getArgument(0),
                    invocation.getArgument(1)
            );
        }).when(friendRequestRepository).findVisibleIncomingPending(
                eq(actorId),
                any(Pageable.class)
        );

        assertThat(queryService.getIncomingRequests(
                actorId,
                PageRequest.of(0, 10)
        )).isEmpty();
        assertThat(springReadOnly).isTrue();
        assertThat(springIsolation).hasValue(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        assertThat(dbReadOnly).hasValue("on");
        assertThat(dbIsolation).hasValue("repeatable read");

        TransactionTemplate weaker = new TransactionTemplate(
                transactionManager
        );
        weaker.setReadOnly(true);
        weaker.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> weaker.execute(status ->
                queryService.getOutgoingRequests(actorId, PageRequest.of(0, 10))
        )).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void concurrentAccept_keepsRunningRepeatableReadQueryOnConsistentSnapshot() {
        UUID actorId = createUser(true, true, "Actor", "snap_accept_actor");
        UUID senderId = createUser(true, true, "Sender", "snap_accept_sender");
        UUID requestId = friendRequestService.send(senderId, actorId);
        SelectionGate gate = coordinateIncomingSelection(actorId);

        Future<Slice<FriendRequestSummary>> running = executor.submit(() ->
                queryService.getIncomingRequests(actorId, PageRequest.of(0, 10))
        );
        awaitLatch(gate.selected(), "incoming selection");
        friendRequestService.accept(actorId, requestId);
        gate.release().countDown();

        assertThat(await(running).getContent())
                .singleElement()
                .extracting(
                        FriendRequestSummary::requestId,
                        FriendRequestSummary::userId,
                        FriendRequestSummary::username
                )
                .containsExactly(requestId, senderId, "snap_accept_sender");
        assertThat(queryService.getIncomingRequests(
                actorId,
                PageRequest.of(0, 10)
        )).isEmpty();
    }

    @Test
    void concurrentBlock_keepsRunningOutgoingQueryConsistentUntilCommittedRead() {
        UUID actorId = createUser(true, true, "Actor", "snap_block_actor");
        UUID recipientId = createUser(
                true,
                true,
                "Recipient",
                "snap_block_recipient"
        );
        UUID requestId = friendRequestService.send(actorId, recipientId);
        SelectionGate gate = coordinateOutgoingSelection(actorId);

        Future<Slice<FriendRequestSummary>> running = executor.submit(() ->
                queryService.getOutgoingRequests(actorId, PageRequest.of(0, 10))
        );
        awaitLatch(gate.selected(), "outgoing selection");
        friendManagementService.block(actorId, recipientId);
        gate.release().countDown();

        assertThat(await(running).getContent())
                .singleElement()
                .extracting(
                        FriendRequestSummary::requestId,
                        FriendRequestSummary::userId,
                        FriendRequestSummary::username
                )
                .containsExactly(
                        requestId,
                        recipientId,
                        "snap_block_recipient"
                );
        assertThat(queryService.getOutgoingRequests(
                actorId,
                PageRequest.of(0, 10)
        )).isEmpty();
    }

    private SelectionGate coordinateIncomingSelection(UUID actorId) {
        CountDownLatch selected = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        releaseSignals.add(release);
        AtomicInteger pauses = new AtomicInteger();
        doAnswer(invocation -> {
            Slice<PendingFriendRequestCandidate> result =
                    productionFriendRequestQueries.findVisibleIncomingPending(
                            invocation.getArgument(0),
                            invocation.getArgument(1)
                    );
            if (pauses.compareAndSet(0, 1)) {
                selected.countDown();
                awaitLatch(release, "incoming query reader release");
            }
            return result;
        }).when(friendRequestRepository).findVisibleIncomingPending(
                eq(actorId),
                any(Pageable.class)
        );
        return new SelectionGate(selected, release);
    }

    private SelectionGate coordinateOutgoingSelection(UUID actorId) {
        CountDownLatch selected = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        releaseSignals.add(release);
        AtomicInteger pauses = new AtomicInteger();
        doAnswer(invocation -> {
            Slice<PendingFriendRequestCandidate> result =
                    productionFriendRequestQueries.findVisibleOutgoingPending(
                            invocation.getArgument(0),
                            invocation.getArgument(1)
                    );
            if (pauses.compareAndSet(0, 1)) {
                selected.countDown();
                awaitLatch(release, "outgoing query reader release");
            }
            return result;
        }).when(friendRequestRepository).findVisibleOutgoingPending(
                eq(actorId),
                any(Pageable.class)
        );
        return new SelectionGate(selected, release);
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username
    ) {
        UUID userId = UUID.randomUUID();
        OffsetDateTime timestamp = BASE_TIME.atOffset(ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    created_at, updated_at, email_verified_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :createdAt, :updatedAt, :verifiedAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", displayName)
                .param("createdAt", timestamp)
                .param("updatedAt", timestamp)
                .param(
                        "verifiedAt",
                        verified ? timestamp : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .update();
        if (onboarded) {
            jdbcClient.sql("""
                    INSERT INTO user_profiles (
                        user_id, username, created_at, updated_at
                    ) VALUES (
                        :userId, :username, :createdAt, :updatedAt
                    )
                    """)
                    .param("userId", userId)
                    .param("username", username)
                    .param("createdAt", timestamp)
                    .param("updatedAt", timestamp)
                    .update();
        }
        createdUserIds.add(userId);
        return userId;
    }

    private void setAvatar(UUID userId, String avatarObjectKey) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET avatar_object_key = :avatarObjectKey
                WHERE user_id = :userId
                """)
                .param("avatarObjectKey", avatarObjectKey)
                .param("userId", userId)
                .update();
    }

    private UUID insertRequest(
            UUID requestId,
            UUID requesterId,
            UUID recipientId,
            FriendRequestStatus status,
            Instant createdAt,
            Instant resolvedAt
    ) {
        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id, status,
                    created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId, :status,
                    :createdAt, :resolvedAt
                )
                """)
                .param("id", requestId)
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("status", status.name())
                .param("createdAt", createdAt.atOffset(ZoneOffset.UTC))
                .param(
                        "resolvedAt",
                        resolvedAt == null
                                ? null
                                : resolvedAt.atOffset(ZoneOffset.UTC),
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .update();
        return requestId;
    }

    private void insertBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", BASE_TIME.atOffset(ZoneOffset.UTC))
                .update();
    }

    private String requestStatus(UUID requestId) {
        return jdbcClient.sql(
                "SELECT status FROM friend_requests WHERE id = :id"
        ).param("id", requestId).query(String.class).single();
    }

    private String currentSetting(String name) {
        return jdbcClient.sql("SELECT current_setting(:name)")
                .param("name", name)
                .query(String.class)
                .single();
    }

    private void assertIneligible(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        FriendRequestFailureReason
                                                .ACTOR_NOT_ELIGIBLE
                                )
                );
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

    private static UUID uuid(long value) {
        return new UUID(0L, value);
    }

    private record SelectionGate(
            CountDownLatch selected,
            CountDownLatch release
    ) {
    }
}
