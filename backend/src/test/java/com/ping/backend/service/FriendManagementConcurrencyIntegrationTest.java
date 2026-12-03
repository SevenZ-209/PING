package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.repository.impl.FriendshipQueriesImpl;
import com.ping.backend.service.model.FriendSummary;
import com.ping.backend.support.MutableClock;
import jakarta.persistence.EntityManager;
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
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import java.util.Optional;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=12",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import({
        FriendManagementConcurrencyIntegrationTest.ClockConfiguration.class,
        FriendManagementConcurrencyIntegrationTest.LockConfiguration.class
})
@Execution(ExecutionMode.SAME_THREAD)
class FriendManagementConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-06-01T10:15:30.123456Z");

    private static final Instant CREATED_AT =
            INITIAL_TIME.minus(Duration.ofHours(2));

    private static final int WAIT_SECONDS = 15;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock friendManagementConcurrencyClock() {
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
    private FriendManagementService managementService;

    @Autowired
    private FriendRequestService requestService;

    @Autowired
    private FriendManagementQueryService queryService;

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

    @Autowired
    private EntityManager entityManager;

    @MockitoSpyBean
    private FriendshipRepository friendshipRepository;

    private final List<UUID> createdUserIds = new ArrayList<>();

    private ExecutorService executor;

    private FriendshipQueriesImpl productionFriendshipQueries;

    @BeforeEach
    void setUp() {
        clock.setInstant(INITIAL_TIME);
        coordinatingLock.clearPlan();
        executor = Executors.newFixedThreadPool(3);
        productionFriendshipQueries = new FriendshipQueriesImpl(
                entityManager
        );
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
    void blockAndSend_bothLockOrdersObserveCommittedState() {
        UUID firstActor = createEligibleUser("block_send_first_actor");
        UUID firstTarget = createEligibleUser("block_send_first_target");
        UserPair firstPair = UserPair.of(firstActor, firstTarget);

        RaceOutcomes blockFirst = runAdvisoryRace(
                firstPair,
                () -> {
                    managementService.block(firstActor, firstTarget);
                    return null;
                },
                () -> requestService.send(firstActor, firstTarget),
                INITIAL_TIME.plusSeconds(10)
        );

        assertThat(blockFirst.holder().successful()).isTrue();
        assertRequestFailure(
                blockFirst.waiter(),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );
        assertThat(blockRow(firstActor, firstTarget))
                .hasValue(new BlockRow(
                        firstActor,
                        firstTarget,
                        INITIAL_TIME
                ));
        assertThat(requestRows(firstPair)).isEmpty();
        assertThat(friendshipCount(firstPair)).isZero();
        assertThat(activeFriendshipCount(firstPair)).isZero();

        UUID secondActor = createEligibleUser("send_block_second_actor");
        UUID secondTarget = createEligibleUser("send_block_second_target");
        UserPair secondPair = UserPair.of(secondActor, secondTarget);
        Instant waitingBlockTime = INITIAL_TIME.plusSeconds(20);

        RaceOutcomes sendFirst = runAdvisoryRace(
                secondPair,
                () -> requestService.send(secondActor, secondTarget),
                () -> {
                    managementService.block(secondActor, secondTarget);
                    return null;
                },
                waitingBlockTime
        );

        assertThat(sendFirst.holder().successful()).isTrue();
        assertThat(sendFirst.waiter().successful()).isTrue();
        UUID requestId = (UUID) sendFirst.holder().value();
        assertThat(requestRow(requestId)).isEqualTo(new RequestRow(
                requestId,
                secondActor,
                secondTarget,
                "BLOCKED",
                INITIAL_TIME,
                waitingBlockTime
        ));
        assertThat(blockRow(secondActor, secondTarget))
                .hasValue(new BlockRow(
                        secondActor,
                        secondTarget,
                        waitingBlockTime
                ));
        assertThat(friendshipCount(secondPair)).isZero();
        assertThat(activeFriendshipCount(secondPair)).isZero();
    }

    @Test
    void blockAndAccept_bothLockOrdersPreserveLifecycleHistory() {
        UUID requester = createEligibleUser("accept_block_requester");
        UUID recipient = createEligibleUser("accept_block_recipient");
        UUID requestId = insertPendingRequest(requester, recipient);
        RequestRow originalRequest = requestRow(requestId);
        UserPair pair = UserPair.of(requester, recipient);
        Instant waitingBlockTime = INITIAL_TIME.plusSeconds(30);

        RaceOutcomes acceptFirst = runAdvisoryRace(
                pair,
                () -> requestService.accept(recipient, requestId),
                () -> {
                    managementService.block(recipient, requester);
                    return null;
                },
                waitingBlockTime
        );

        assertThat(acceptFirst.holder().successful()).isTrue();
        assertThat(acceptFirst.waiter().successful()).isTrue();
        assertThat(requestRow(requestId)).isEqualTo(new RequestRow(
                originalRequest.id(),
                originalRequest.requesterId(),
                originalRequest.recipientId(),
                "ACCEPTED",
                originalRequest.createdAt(),
                INITIAL_TIME
        ));
        assertThat(blockRow(recipient, requester)).hasValue(new BlockRow(
                recipient,
                requester,
                waitingBlockTime
        ));
        FriendshipRow ended = onlyFriendship(pair);
        assertThat(ended.endedAt()).isEqualTo(waitingBlockTime);
        assertThat(ended.endedBy()).isEqualTo(recipient);
        assertThat(ended.endReason()).isEqualTo("BLOCKED");
        assertThat(friendshipCount(pair)).isEqualTo(1);
        assertThat(activeFriendshipCount(pair)).isZero();

        UUID requesterTwo = createEligibleUser("block_accept_requester");
        UUID recipientTwo = createEligibleUser("block_accept_recipient");
        UUID requestTwo = insertPendingRequest(requesterTwo, recipientTwo);
        RequestRow originalRequestTwo = requestRow(requestTwo);
        UserPair pairTwo = UserPair.of(requesterTwo, recipientTwo);

        RaceOutcomes blockFirst = runAdvisoryRace(
                pairTwo,
                () -> {
                    managementService.block(recipientTwo, requesterTwo);
                    return null;
                },
                () -> requestService.accept(recipientTwo, requestTwo),
                INITIAL_TIME.plusSeconds(40)
        );

        assertThat(blockFirst.holder().successful()).isTrue();
        assertRequestFailure(
                blockFirst.waiter(),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );
        assertThat(requestRow(requestTwo)).isEqualTo(new RequestRow(
                originalRequestTwo.id(),
                originalRequestTwo.requesterId(),
                originalRequestTwo.recipientId(),
                "BLOCKED",
                originalRequestTwo.createdAt(),
                INITIAL_TIME
        ));
        assertThat(blockRow(recipientTwo, requesterTwo))
                .hasValue(new BlockRow(
                        recipientTwo,
                        requesterTwo,
                        INITIAL_TIME
                ));
        assertThat(friendshipCount(pairTwo)).isZero();
        assertThat(activeFriendshipCount(pairTwo)).isZero();
    }

    @ParameterizedTest(name = "blockFirst={1}, terminal={0}")
    @MethodSource("blockAndTerminalOrders")
    void blockAndDeclineOrCancel_preserveWinningTerminalState(
            TerminalOperation terminal,
            boolean blockFirst
    ) {
        UUID requester = createEligibleUser(
                terminal.name().toLowerCase() + "_requester"
        );
        UUID recipient = createEligibleUser(
                terminal.name().toLowerCase() + "_recipient"
        );
        UUID requestId = insertPendingRequest(requester, recipient);
        RequestRow originalRequest = requestRow(requestId);
        UserPair pair = UserPair.of(requester, recipient);
        UUID blocker = terminal == TerminalOperation.DECLINE
                ? recipient
                : requester;
        UUID target = blocker.equals(requester) ? recipient : requester;
        Instant waiterTime = INITIAL_TIME.plusSeconds(50);

        Callable<Object> block = () -> {
            managementService.block(blocker, target);
            return null;
        };
        Callable<Object> resolution = () -> {
            invokeTerminal(terminal, requester, recipient, requestId);
            return null;
        };
        RaceOutcomes outcomes = runAdvisoryRace(
                pair,
                blockFirst ? block : resolution,
                blockFirst ? resolution : block,
                waiterTime
        );

        assertThat(outcomes.holder().successful()).isTrue();
        if (blockFirst) {
            assertRequestFailure(
                    outcomes.waiter(),
                    FriendRequestFailureReason.REQUEST_NOT_PENDING
            );
            assertThat(requestRow(requestId)).isEqualTo(new RequestRow(
                    originalRequest.id(),
                    originalRequest.requesterId(),
                    originalRequest.recipientId(),
                    "BLOCKED",
                    originalRequest.createdAt(),
                    INITIAL_TIME
            ));
        } else {
            assertThat(outcomes.waiter().successful()).isTrue();
            assertThat(requestRow(requestId)).isEqualTo(new RequestRow(
                    originalRequest.id(),
                    originalRequest.requesterId(),
                    originalRequest.recipientId(),
                    terminal.status(),
                    originalRequest.createdAt(),
                    INITIAL_TIME
            ));
        }
        Instant blockTime = blockFirst ? INITIAL_TIME : waiterTime;
        assertThat(blockRow(blocker, target)).hasValue(new BlockRow(
                blocker,
                target,
                blockTime
        ));
        assertThat(friendshipCount(pair)).isZero();
        assertThat(activeFriendshipCount(pair)).isZero();
    }

    private static Stream<Arguments> blockAndTerminalOrders() {
        return Stream.of(
                Arguments.of(TerminalOperation.DECLINE, true),
                Arguments.of(TerminalOperation.DECLINE, false),
                Arguments.of(TerminalOperation.CANCEL, true),
                Arguments.of(TerminalOperation.CANCEL, false)
        );
    }

    @Test
    void unfriendAndSend_bothLockOrdersRespectActiveLifecycle() {
        UUID first = createEligibleUser("unfriend_send_first");
        UUID second = createEligibleUser("unfriend_send_second");
        UserPair pair = UserPair.of(first, second);
        UUID friendshipId = insertFriendship(first, second, CREATED_AT);
        Instant sendTime = INITIAL_TIME.plusSeconds(60);

        RaceOutcomes unfriendFirst = runAdvisoryRace(
                pair,
                () -> {
                    managementService.unfriend(first, second);
                    return null;
                },
                () -> requestService.send(first, second),
                sendTime
        );

        assertThat(unfriendFirst.holder().successful()).isTrue();
        assertThat(unfriendFirst.waiter().successful()).isTrue();
        assertThat(friendshipRow(friendshipId).endReason())
                .isEqualTo("UNFRIENDED");
        assertThat(friendshipRow(friendshipId).endedAt())
                .isEqualTo(INITIAL_TIME);
        assertThat(friendshipCount(pair)).isEqualTo(1);
        assertThat(activeFriendshipCount(pair)).isZero();
        UUID pendingId = (UUID) unfriendFirst.waiter().value();
        assertThat(requestRow(pendingId).createdAt()).isEqualTo(sendTime);
        assertThat(requestRow(pendingId).status()).isEqualTo("PENDING");
        assertThat(requestRow(pendingId).resolvedAt()).isNull();

        UUID third = createEligibleUser("send_unfriend_first");
        UUID fourth = createEligibleUser("send_unfriend_second");
        UserPair secondPair = UserPair.of(third, fourth);
        UUID secondFriendship = insertFriendship(third, fourth, CREATED_AT);
        Instant unfriendTime = INITIAL_TIME.plusSeconds(70);

        RaceOutcomes sendFirst = runAdvisoryRace(
                secondPair,
                () -> requestService.send(third, fourth),
                () -> {
                    managementService.unfriend(third, fourth);
                    return null;
                },
                unfriendTime
        );

        assertRequestFailure(
                sendFirst.holder(),
                FriendRequestFailureReason.ALREADY_FRIENDS
        );
        assertThat(sendFirst.waiter().successful()).isTrue();
        assertThat(requestRows(secondPair)).isEmpty();
        assertThat(friendshipRow(secondFriendship).endedAt())
                .isEqualTo(unfriendTime);
        assertThat(friendshipRow(secondFriendship).endReason())
                .isEqualTo("UNFRIENDED");
        assertThat(friendshipCount(secondPair)).isEqualTo(1);
        assertThat(activeFriendshipCount(secondPair)).isZero();
    }

    @Test
    void blockUnblockAndConcurrentBlocks_preserveDirectionality() {
        UUID first = createEligibleUser("unblock_block_first");
        UUID second = createEligibleUser("unblock_block_second");
        UserPair pair = UserPair.of(first, second);
        insertBlock(first, second, CREATED_AT);
        Instant recreatedAt = INITIAL_TIME.plusSeconds(80);

        RaceOutcomes unblockFirst = runAdvisoryRace(
                pair,
                () -> {
                    managementService.unblock(first, second);
                    return null;
                },
                () -> {
                    managementService.block(first, second);
                    return null;
                },
                recreatedAt
        );
        assertThat(unblockFirst.holder().successful()).isTrue();
        assertThat(unblockFirst.waiter().successful()).isTrue();
        assertThat(blockRow(first, second))
                .hasValue(new BlockRow(first, second, recreatedAt));

        UUID third = createEligibleUser("block_unblock_first");
        UUID fourth = createEligibleUser("block_unblock_second");
        UserPair secondPair = UserPair.of(third, fourth);
        insertBlock(third, fourth, CREATED_AT);
        RaceOutcomes blockFirst = runAdvisoryRace(
                secondPair,
                () -> {
                    managementService.block(third, fourth);
                    return null;
                },
                () -> {
                    managementService.unblock(third, fourth);
                    return null;
                },
                INITIAL_TIME.plusSeconds(90)
        );
        assertThat(blockFirst.holder().successful()).isTrue();
        assertThat(blockFirst.waiter().successful()).isTrue();
        assertThat(blockRow(third, fourth)).isEmpty();

        UUID fifth = createEligibleUser("same_block_first");
        UUID sixth = createEligibleUser("same_block_second");
        UserPair thirdPair = UserPair.of(fifth, sixth);
        RaceOutcomes sameDirection = runAdvisoryRace(
                thirdPair,
                () -> {
                    managementService.block(fifth, sixth);
                    return null;
                },
                () -> {
                    managementService.block(fifth, sixth);
                    return null;
                },
                INITIAL_TIME.plusSeconds(100)
        );
        assertThat(sameDirection.holder().successful()).isTrue();
        assertThat(sameDirection.waiter().successful()).isTrue();
        assertThat(blockRow(fifth, sixth))
                .hasValue(new BlockRow(fifth, sixth, INITIAL_TIME));

        UUID seventh = createEligibleUser("reverse_block_first");
        UUID eighth = createEligibleUser("reverse_block_second");
        UserPair fourthPair = UserPair.of(seventh, eighth);
        Instant reverseTime = INITIAL_TIME.plusSeconds(110);
        RaceOutcomes reverse = runAdvisoryRace(
                fourthPair,
                () -> {
                    managementService.block(seventh, eighth);
                    return null;
                },
                () -> {
                    managementService.block(eighth, seventh);
                    return null;
                },
                reverseTime
        );
        assertThat(reverse.holder().successful()).isTrue();
        assertThat(reverse.waiter().successful()).isTrue();
        assertThat(blockRow(seventh, eighth))
                .hasValue(new BlockRow(seventh, eighth, INITIAL_TIME));
        assertThat(blockRow(eighth, seventh))
                .hasValue(new BlockRow(eighth, seventh, reverseTime));
    }

    @Test
    void unblockLockTimeout_preservesAllDirectionalBlocks() {
        UUID first = createEligibleUser("timeout_first");
        UUID second = createEligibleUser("timeout_second");
        UserPair pair = UserPair.of(first, second);
        insertBlock(first, second, CREATED_AT);
        insertBlock(second, first, CREATED_AT.plusSeconds(1));
        BlockRow forward = blockRow(first, second).orElseThrow();
        BlockRow reverse = blockRow(second, first).orElseThrow();
        LockPlan plan = coordinatingLock.plan(pair, 1);
        IndependentLockGate holderGate = new IndependentLockGate();
        Future<Void> holder = holdIndependentAdvisoryLock(pair, holderGate);

        awaitLatch(holderGate.acquired(), "independent advisory lock");
        Future<Outcome> waiter = submit(() -> capture(() -> {
            managementService.unblock(first, second);
            return null;
        }));
        awaitEntered(plan.gate(0));
        awaitDatabaseBlocking(
                plan.gate(0).backendPid(),
                holderGate.backendPid()
        );

        Outcome outcome = await(waiter);
        assertThat(outcome.failure())
                .isInstanceOf(RelationshipLockContentionException.class);
        assertThat(blockRow(first, second)).hasValue(forward);
        assertThat(blockRow(second, first)).hasValue(reverse);

        holderGate.release();
        await(holder);
    }

    @Test
    void repeatableRead_profileEnrichmentUsesSelectionSnapshot() {
        UUID owner = createEligibleUser("snapshot_profile_owner");
        UUID viewer = createEligibleUser("snapshot_profile_viewer");
        UUID member = createEligibleUser("snapshot_profile_old");
        String username = "snapshot_profile_old";
        String originalAvatar = "avatars/original.png";
        String updatedAvatar = "avatars/updated.png";
        setVisibility(owner, FriendListVisibility.PUBLIC, CREATED_AT);
        setAvatar(member, originalAvatar, CREATED_AT);
        insertFriendship(owner, member, CREATED_AT);
        SnapshotGate gate = coordinateVisibleSelection(owner, viewer);

        Future<Slice<FriendSummary>> reader = submit(() ->
                queryService.getFriendList(
                        viewer,
                        owner,
                        PageRequest.of(0, 10)
                ));
        awaitLatch(gate.selected(), "friend-list database selection");

        jdbcClient.sql("""
                UPDATE user_profiles
                SET avatar_object_key = :avatarObjectKey,
                    updated_at = :updatedAt
                WHERE user_id = :userId
                """)
                .param("avatarObjectKey", updatedAvatar)
                .param("updatedAt", dbTime(INITIAL_TIME.plusSeconds(120)))
                .param("userId", member)
                .update();
        gate.release();

        List<FriendSummary> runningSnapshot = await(reader).getContent();
        assertThat(runningSnapshot)
                .extracting(FriendSummary::avatarObjectKey)
                .containsExactly(originalAvatar);
        assertThat(runningSnapshot)
                .extracting(FriendSummary::username)
                .containsExactly(username);
        List<FriendSummary> newSnapshot = queryService.getFriendList(
                viewer,
                owner,
                PageRequest.of(0, 10)
        ).getContent();
        assertThat(newSnapshot)
                .extracting(FriendSummary::avatarObjectKey)
                .containsExactly(updatedAvatar);
        assertThat(newSnapshot)
                .extracting(FriendSummary::username)
                .containsExactly(username);
    }

    @Test
    void repeatableRead_visibilityAuthorizationUsesOneSnapshot() {
        UUID owner = createEligibleUser("snapshot_vis_owner");
        UUID viewer = createEligibleUser("snapshot_vis_viewer");
        UUID member = createEligibleUser("snapshot_vis_member");
        setVisibility(owner, FriendListVisibility.PUBLIC, CREATED_AT);
        insertFriendship(owner, member, CREATED_AT);
        SnapshotGate gate = coordinateVisibleSelection(owner, viewer);

        Future<Slice<FriendSummary>> reader = submit(() ->
                queryService.getFriendList(
                        viewer,
                        owner,
                        PageRequest.of(0, 10)
                ));
        awaitLatch(gate.selected(), "authorized friend-list selection");

        clock.setInstant(INITIAL_TIME.plusSeconds(130));
        managementService.updateFriendListVisibility(
                owner,
                FriendListVisibility.PRIVATE
        );
        gate.release();

        assertThat(await(reader).getContent())
                .extracting(FriendSummary::userId)
                .containsExactly(member);
        assertThatThrownBy(() -> queryService.getFriendList(
                viewer,
                owner,
                PageRequest.of(0, 10)
        )).isInstanceOfSatisfying(
                FriendManagementException.class,
                exception -> assertThat(exception.getReason()).isEqualTo(
                        FriendManagementFailureReason
                                .FRIEND_LIST_NOT_ACCESSIBLE
                )
        );
    }

    @Test
    void profileRowLock_waitingNoOpPreservesCommittedTimestamp() {
        UUID actor = createEligibleUser("profile_noop_actor");
        Instant holderTime = INITIAL_TIME.plusSeconds(140);
        ProfileLockGate holderGate = new ProfileLockGate();
        Future<Void> holder = holdProfileRow(
                actor,
                FriendListVisibility.PUBLIC,
                holderTime,
                holderGate
        );
        awaitLatch(holderGate.acquired(), "profile row lock");

        clock.setInstant(INITIAL_TIME.plusSeconds(150));
        Future<Outcome> waiter = submit(() -> capture(() -> {
            managementService.updateFriendListVisibility(
                    actor,
                    FriendListVisibility.PUBLIC
            );
            return null;
        }));
        int waitingPid = awaitDatabaseBlocking(holderGate.backendPid());
        assertThat(waitingPid).isPositive();
        assertThat(waiter.isDone()).isFalse();

        holderGate.release();
        await(holder);
        assertThat(await(waiter).successful()).isTrue();
        assertThat(profileState(actor)).isEqualTo(new ProfileState(
                FriendListVisibility.PUBLIC.name(),
                holderTime
        ));
    }

    @Test
    void profileRowLock_waitingUpdateUsesPostLockClockAndUnrelatedRowProceeds() {
        UUID actor = createEligibleUser("profile_waiter_actor");
        UUID unrelated = createEligibleUser("profile_unrelated_actor");
        ProfileLockGate holderGate = new ProfileLockGate();
        Future<Void> holder = holdProfileRow(
                actor,
                null,
                null,
                holderGate
        );
        awaitLatch(holderGate.acquired(), "profile row lock");

        Future<Outcome> waiter = submit(() -> capture(() -> {
            managementService.updateFriendListVisibility(
                    actor,
                    FriendListVisibility.PUBLIC
            );
            return null;
        }));
        int waitingPid = awaitDatabaseBlocking(holderGate.backendPid());
        assertThat(waitingPid).isPositive();
        assertThat(waiter.isDone()).isFalse();

        managementService.updateFriendListVisibility(
                unrelated,
                FriendListVisibility.FRIENDS_ONLY
        );
        assertThat(profileState(unrelated).visibility())
                .isEqualTo(FriendListVisibility.FRIENDS_ONLY.name());

        Instant postLockTime = INITIAL_TIME.plusSeconds(160)
                .plusNanos(789);
        clock.setInstant(postLockTime);
        holderGate.release();
        await(holder);
        assertThat(await(waiter).successful()).isTrue();
        assertThat(profileState(actor)).isEqualTo(new ProfileState(
                FriendListVisibility.PUBLIC.name(),
                postLockTime.truncatedTo(ChronoUnit.MICROS)
        ));
    }

    private RaceOutcomes runAdvisoryRace(
            UserPair pair,
            Callable<Object> holderOperation,
            Callable<Object> waiterOperation,
            Instant waiterTime
    ) {
        clock.setInstant(INITIAL_TIME);
        LockPlan plan = coordinatingLock.plan(pair, 2);
        Future<Outcome> holder = submit(() -> capture(holderOperation));
        awaitAcquired(plan.gate(0));

        Future<Outcome> waiter = submit(() -> capture(waiterOperation));
        assertAdvisoryBlocked(plan, holder, waiter);

        plan.gate(0).release();
        Outcome holderOutcome = await(holder);
        awaitAcquired(plan.gate(1));
        clock.setInstant(waiterTime);
        plan.gate(1).release();
        Outcome waiterOutcome = await(waiter);
        coordinatingLock.clearPlan();

        return new RaceOutcomes(holderOutcome, waiterOutcome);
    }

    private void invokeTerminal(
            TerminalOperation terminal,
            UUID requester,
            UUID recipient,
            UUID requestId
    ) {
        if (terminal == TerminalOperation.DECLINE) {
            requestService.decline(recipient, requestId);
        } else {
            requestService.cancel(requester, requestId);
        }
    }

    private SnapshotGate coordinateVisibleSelection(
            UUID ownerId,
            UUID viewerId
    ) {
        SnapshotGate gate = new SnapshotGate();
        doAnswer(invocation -> {
            Pageable pageable = invocation.getArgument(2);
            Slice<UUID> selected = productionFriendshipQueries
                    .findVisibleActiveFriendUserIds(
                            ownerId,
                            viewerId,
                            pageable
                    );
            if (gate.pauseOnce().compareAndSet(0, 1)) {
                gate.selected().countDown();
                awaitLatch(gate.releaseSignal(), "snapshot reader release");
            }
            return selected;
        }).when(friendshipRepository).findVisibleActiveFriendUserIds(
                eq(ownerId), eq(viewerId), any(Pageable.class)
        );
        return gate;
    }

    private Future<Void> holdIndependentAdvisoryLock(
            UserPair pair,
            IndependentLockGate gate
    ) {
        return submit(() -> {
            TransactionTemplate template = newTransactionTemplate();
            template.executeWithoutResult(status -> {
                gate.backendPidValue().set(currentBackendPid());
                productionLock.acquire(pair);
                gate.acquired().countDown();
                awaitLatch(gate.releaseSignal(), "advisory holder release");
            });
            return null;
        });
    }

    private Future<Void> holdProfileRow(
            UUID userId,
            FriendListVisibility visibility,
            Instant updatedAt,
            ProfileLockGate gate
    ) {
        return submit(() -> {
            TransactionTemplate template = newTransactionTemplate();
            template.executeWithoutResult(status -> {
                gate.backendPidValue().set(currentBackendPid());
                jdbcClient.sql("""
                        SELECT user_id FROM user_profiles
                        WHERE user_id = :userId
                        FOR UPDATE
                        """)
                        .param("userId", userId)
                        .query(UUID.class)
                        .single();
                if (visibility != null) {
                    jdbcClient.sql("""
                            UPDATE user_profiles
                            SET friend_list_visibility = :visibility,
                                updated_at = :updatedAt
                            WHERE user_id = :userId
                            """)
                            .param("visibility", visibility.name())
                            .param("updatedAt", dbTime(updatedAt))
                            .param("userId", userId)
                            .update();
                }
                gate.acquired().countDown();
                awaitLatch(gate.releaseSignal(), "profile holder release");
            });
            return null;
        });
    }

    private TransactionTemplate newTransactionTemplate() {
        TransactionTemplate template = new TransactionTemplate(
                transactionManager
        );
        template.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );
        template.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        return template;
    }

    private void assertAdvisoryBlocked(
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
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
            pauseForInspection();
        }
        throw new AssertionError("PostgreSQL blocking was not observed");
    }

    private int awaitDatabaseBlocking(int blockingPid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            List<Integer> waitingPids = jdbcClient.sql("""
                    SELECT pid FROM pg_stat_activity
                    WHERE :blockingPid = ANY(pg_blocking_pids(pid))
                    ORDER BY pid
                    """)
                    .param("blockingPid", blockingPid)
                    .query(Integer.class)
                    .list();
            if (!waitingPids.isEmpty()) {
                return waitingPids.get(0);
            }
            pauseForInspection();
        }
        throw new AssertionError("PostgreSQL row blocking was not observed");
    }

    private void pauseForInspection() {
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

    private UUID createEligibleUser(String username) {
        UUID userId = UUID.randomUUID();
        OffsetDateTime createdAt = dbTime(CREATED_AT);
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
                .param("displayName", username)
                .param("createdAt", createdAt)
                .param("verifiedAt", createdAt, Types.TIMESTAMP_WITH_TIMEZONE)
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (
                    user_id, username, created_at, updated_at
                ) VALUES (
                    :userId, :username, :createdAt, :createdAt
                )
                """)
                .param("userId", userId)
                .param("username", username)
                .param("createdAt", createdAt)
                .update();
        createdUserIds.add(userId);
        return userId;
    }

    private UUID insertPendingRequest(UUID requester, UUID recipient) {
        UUID requestId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id, status, created_at
                ) VALUES (
                    :id, :requesterId, :recipientId, 'PENDING', :createdAt
                )
                """)
                .param("id", requestId)
                .param("requesterId", requester)
                .param("recipientId", recipient)
                .param("createdAt", dbTime(CREATED_AT))
                .update();
        return requestId;
    }

    private UUID insertFriendship(
            UUID first,
            UUID second,
            Instant createdAt
    ) {
        UUID friendshipId = UUID.randomUUID();
        UserPair pair = UserPair.of(first, second);
        jdbcClient.sql("""
                INSERT INTO friendships (
                    id, user_low_id, user_high_id, created_at
                ) VALUES (:id, :lowId, :highId, :createdAt)
                """)
                .param("id", friendshipId)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .param("createdAt", dbTime(createdAt))
                .update();
        return friendshipId;
    }

    private void insertBlock(UUID blocker, UUID blocked, Instant createdAt) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blocker)
                .param("blockedId", blocked)
                .param("createdAt", dbTime(createdAt))
                .update();
    }

    private void setVisibility(
            UUID userId,
            FriendListVisibility visibility,
            Instant updatedAt
    ) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET friend_list_visibility = :visibility,
                    updated_at = :updatedAt
                WHERE user_id = :userId
                """)
                .param("visibility", visibility.name())
                .param("updatedAt", dbTime(updatedAt))
                .param("userId", userId)
                .update();
    }

    private void setAvatar(
            UUID userId,
            String avatarObjectKey,
            Instant updatedAt
    ) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET avatar_object_key = :avatarObjectKey,
                    updated_at = :updatedAt
                WHERE user_id = :userId
                """)
                .param("avatarObjectKey", avatarObjectKey)
                .param("updatedAt", dbTime(updatedAt))
                .param("userId", userId)
                .update();
    }

    private RequestRow requestRow(UUID requestId) {
        return jdbcClient.sql("""
                SELECT id, requester_id, recipient_id,
                       status, created_at, resolved_at
                FROM friend_requests WHERE id = :requestId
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

    private List<RequestRow> requestRows(UserPair pair) {
        return jdbcClient.sql("""
                SELECT id, requester_id, recipient_id,
                       status, created_at, resolved_at
                FROM friend_requests
                WHERE (requester_id = :lowId AND recipient_id = :highId)
                   OR (requester_id = :highId AND recipient_id = :lowId)
                ORDER BY created_at, id
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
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
                .list();
    }

    private FriendshipRow friendshipRow(UUID friendshipId) {
        return jdbcClient.sql("""
                SELECT id, user_low_id, user_high_id, created_at,
                       ended_at, ended_by, end_reason
                FROM friendships WHERE id = :friendshipId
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

    private FriendshipRow onlyFriendship(UserPair pair) {
        return jdbcClient.sql("""
                SELECT id, user_low_id, user_high_id, created_at,
                       ended_at, ended_by, end_reason
                FROM friendships
                WHERE user_low_id = :lowId AND user_high_id = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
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

    private Optional<BlockRow> blockRow(UUID blocker, UUID blocked) {
        return jdbcClient.sql("""
                SELECT blocker_id, blocked_id, created_at
                FROM user_blocks
                WHERE blocker_id = :blockerId AND blocked_id = :blockedId
                """)
                .param("blockerId", blocker)
                .param("blockedId", blocked)
                .query((row, rowNumber) -> new BlockRow(
                        row.getObject("blocker_id", UUID.class),
                        row.getObject("blocked_id", UUID.class),
                        row.getObject("created_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .optional();
    }

    private ProfileState profileState(UUID userId) {
        return jdbcClient.sql("""
                SELECT friend_list_visibility, updated_at
                FROM user_profiles WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new ProfileState(
                        row.getString("friend_list_visibility"),
                        row.getObject("updated_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .single();
    }

    private long friendshipCount(UserPair pair) {
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM friendships
                WHERE user_low_id = :lowId AND user_high_id = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private long activeFriendshipCount(UserPair pair) {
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

    private int currentBackendPid() {
        return jdbcClient.sql("SELECT pg_backend_pid()")
                .query(Integer.class)
                .single();
    }

    private void assertRequestFailure(
            Outcome outcome,
            FriendRequestFailureReason reason
    ) {
        assertThat(outcome.failure())
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(reason)
                );
    }

    private Outcome capture(Callable<Object> operation) {
        try {
            return new Outcome(operation.call(), null);
        } catch (Throwable failure) {
            return new Outcome(null, failure);
        }
    }

    private <T> Future<T> submit(Callable<T> task) {
        return executor.submit(task);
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

    private enum TerminalOperation {
        DECLINE("DECLINED"),
        CANCEL("CANCELLED");

        private final String status;

        TerminalOperation(String status) {
            this.status = status;
        }

        private String status() {
            return status;
        }
    }

    private record Outcome(Object value, Throwable failure) {

        private boolean successful() {
            return failure == null;
        }
    }

    private record RaceOutcomes(Outcome holder, Outcome waiter) {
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

    private record BlockRow(
            UUID blockerId,
            UUID blockedId,
            Instant createdAt
    ) {
    }

    private record ProfileState(String visibility, Instant updatedAt) {
    }

    private record SnapshotGate(
            CountDownLatch selected,
            CountDownLatch releaseSignal,
            AtomicInteger pauseOnce
    ) {

        private SnapshotGate() {
            this(
                    new CountDownLatch(1),
                    new CountDownLatch(1),
                    new AtomicInteger()
            );
        }

        private void release() {
            releaseSignal.countDown();
        }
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

    private record ProfileLockGate(
            CountDownLatch acquired,
            CountDownLatch releaseSignal,
            AtomicInteger backendPidValue
    ) {

        private ProfileLockGate() {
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
