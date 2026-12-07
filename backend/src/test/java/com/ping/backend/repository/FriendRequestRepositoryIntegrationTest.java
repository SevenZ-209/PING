package com.ping.backend.repository;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.entity.FriendRequestStatus;
import com.ping.backend.entity.UserPair;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TransactionRequiredException;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class FriendRequestRepositoryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    private static final Instant LATER =
            Instant.parse("2026-01-01T00:01:00.654321Z");

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private FriendRequestRepository friendRequestRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transactionTemplate;

    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void cleanupTestData() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("""
                    DELETE FROM users
                    WHERE id = :userId
                    """)
                    .param("userId", userId)
                    .update();
        }

        createdUserIds.clear();
    }

    @Test
    void repositoryInfrastructure_discoversBothCustomFragments() {
        assertThat(postgres.isRunning()).isTrue();
        assertThat(friendRequestRepository).isNotNull();
        assertThat(friendRequestRepository)
                .isInstanceOf(FriendRequestCommands.class)
                .isInstanceOf(FriendRequestQueries.class);
    }

    @Test
    void persist_newRequest_insertsAssignedIdAndManagesEntity() {
        UUID requesterId = createUser();
        UUID recipientId = createUser();
        FriendRequest request = newRequest(requesterId, recipientId);

        inTransaction(() -> {
            friendRequestRepository.persist(request);
            assertThat(entityManager.contains(request)).isTrue();
            friendRequestRepository.flush();
            entityManager.clear();

            FriendRequest reloaded = entityManager.find(
                    FriendRequest.class,
                    request.getId()
            );
            assertThat(reloaded).isNotNull();
            assertThat(reloaded.getRequesterId()).isEqualTo(requesterId);
            assertThat(reloaded.getRecipientId()).isEqualTo(recipientId);
            assertThat(reloaded.getStatus())
                    .isEqualTo(FriendRequestStatus.PENDING);
            assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
            assertThat(reloaded.getResolvedAt()).isNull();
        });
    }

    @Test
    void persist_withoutActiveTransaction_isRejected() {
        FriendRequest request = newRequest(createUser(), createUser());

        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive()).isFalse();
        assertThatThrownBy(() -> friendRequestRepository.persist(request))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(TransactionRequiredException.class);
    }

    @Test
    void persist_duplicateRequestId_rejectsInsertWithoutOverwritingHistory() {
        UUID requesterId = createUser();
        UUID recipientId = createUser();
        FriendRequest original = newRequest(requesterId, recipientId);
        original.decline(LATER);
        persistRequest(original);

        FriendRequest duplicate = FriendRequest.create(
                original.getId(),
                createUser(),
                createUser(),
                LATER
        );

        Throwable failure = catchThrowable(() -> inTransaction(() -> {
            friendRequestRepository.persist(duplicate);
            friendRequestRepository.flush();
        }));

        assertUniqueViolation(failure, "pk_friend_requests");

        FriendRequest reloaded = inTransaction(
                () -> friendRequestRepository.findById(
                        original.getId()
                ).orElseThrow()
        );
        assertThat(reloaded.getRequesterId()).isEqualTo(requesterId);
        assertThat(reloaded.getRecipientId()).isEqualTo(recipientId);
        assertThat(reloaded.getStatus())
                .isEqualTo(FriendRequestStatus.DECLINED);
        assertThat(reloaded.getResolvedAt()).isEqualTo(LATER);
    }

    @Test
    void persist_duplicatePendingPair_rejectsSameAndCrossedDirections() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        FriendRequest original = persistRequest(newRequest(
                firstUserId,
                secondUserId
        ));

        FriendRequest sameDirection = newRequest(
                firstUserId,
                secondUserId
        );
        Throwable sameDirectionFailure = catchThrowable(
                () -> inTransaction(() -> {
                    friendRequestRepository.persist(sameDirection);
                    friendRequestRepository.flush();
                })
        );
        assertUniqueViolation(
                sameDirectionFailure,
                "uq_friend_requests_pending_pair"
        );

        FriendRequest crossedDirection = newRequest(
                secondUserId,
                firstUserId
        );
        Throwable crossedDirectionFailure = catchThrowable(
                () -> inTransaction(() -> {
                    friendRequestRepository.persist(crossedDirection);
                    friendRequestRepository.flush();
                })
        );
        assertUniqueViolation(
                crossedDirectionFailure,
                "uq_friend_requests_pending_pair"
        );

        assertThat(requestCountForPair(firstUserId, secondUserId))
                .isEqualTo(1L);
        FriendRequest reloaded = inTransaction(
                () -> friendRequestRepository.findById(
                        original.getId()
                ).orElseThrow()
        );
        assertThat(reloaded.getStatus())
                .isEqualTo(FriendRequestStatus.PENDING);
    }

    @Test
    void findParticipantsById_returnsDirectionalScalarsWithoutManagingEntity() {
        UUID requesterId = createUser();
        UUID recipientId = createUser();
        FriendRequest request = persistRequest(newRequest(
                requesterId,
                recipientId
        ));

        inTransaction(() -> {
            Session hibernateSession = entityManager.unwrap(Session.class);
            assertThat(hibernateSession.getStatistics().getEntityCount())
                    .isZero();

            Optional<FriendRequestParticipants> result =
                    friendRequestRepository.findParticipantsById(
                            request.getId()
                    );

            assertThat(result).contains(new FriendRequestParticipants(
                    requesterId,
                    recipientId
            ));
            assertThat(hibernateSession.getStatistics().getEntityCount())
                    .isZero();
        });
    }

    @Test
    void findParticipantsById_missingRequest_returnsEmpty() {
        Optional<FriendRequestParticipants> result = inTransaction(
                () -> friendRequestRepository.findParticipantsById(
                        UUID.randomUUID()
                )
        );

        assertThat(result).isEmpty();
    }

    @Test
    void findPendingByPair_findsRequestsStoredInEitherDirection() {
        UserPair firstPair = UserPair.of(createUser(), createUser());
        FriendRequest forward = persistRequest(FriendRequest.create(
                UUID.randomUUID(),
                firstPair.lowId(),
                firstPair.highId(),
                CREATED_AT
        ));
        UserPair secondPair = UserPair.of(createUser(), createUser());
        FriendRequest reverse = persistRequest(FriendRequest.create(
                UUID.randomUUID(),
                secondPair.highId(),
                secondPair.lowId(),
                CREATED_AT
        ));

        inTransaction(() -> {
            assertThat(friendRequestRepository.findPendingByPair(firstPair))
                    .map(FriendRequest::getId)
                    .contains(forward.getId());
            assertThat(friendRequestRepository.findPendingByPair(secondPair))
                    .map(FriendRequest::getId)
                    .contains(reverse.getId());
        });
    }

    @Test
    void findPendingByPair_excludesTerminalAndUnrelatedRows() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        FriendRequest declined = newRequest(firstUserId, secondUserId);
        declined.decline(LATER);
        persistRequest(declined);

        UUID unrelatedRequesterId = createUser();
        UUID unrelatedRecipientId = createUser();
        persistRequest(newRequest(
                unrelatedRequesterId,
                unrelatedRecipientId
        ));

        inTransaction(() -> {
            assertThat(friendRequestRepository.findPendingByPair(
                    UserPair.of(firstUserId, secondUserId)
            )).isEmpty();
            assertThat(friendRequestRepository.findPendingByPair(
                    UserPair.of(firstUserId, unrelatedRequesterId)
            )).isEmpty();
        });
    }

    @Test
    void pendingLists_isolateDirectionParticipantsAndTerminalRows() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        UUID thirdUserId = createUser();
        UUID fourthUserId = createUser();
        FriendRequest firstToSecond = persistRequest(newRequest(
                firstUserId,
                secondUserId
        ));
        FriendRequest thirdToSecond = persistRequest(newRequest(
                thirdUserId,
                secondUserId
        ));
        FriendRequest firstToFourth = persistRequest(newRequest(
                firstUserId,
                fourthUserId
        ));
        FriendRequest terminal = newRequest(firstUserId, secondUserId);
        terminal.accept(LATER);
        persistRequest(terminal);

        inTransaction(() -> {
            Slice<FriendRequest> incoming =
                    friendRequestRepository.findIncomingPending(
                            secondUserId,
                            PageRequest.of(0, 10)
                    );
            Slice<FriendRequest> outgoing =
                    friendRequestRepository.findOutgoingPending(
                            firstUserId,
                            PageRequest.of(0, 10)
                    );

            assertThat(incoming.getContent())
                    .extracting(FriendRequest::getId)
                    .containsExactlyInAnyOrder(
                            firstToSecond.getId(),
                            thirdToSecond.getId()
                    )
                    .doesNotContain(terminal.getId());
            assertThat(outgoing.getContent())
                    .extracting(FriendRequest::getId)
                    .containsExactlyInAnyOrder(
                            firstToSecond.getId(),
                            firstToFourth.getId()
                    )
                    .doesNotContain(terminal.getId());
        });
    }

    @Test
    void pendingList_equalTimestamps_ordersByRequestIdAscending() {
        UUID requesterId = createUser();
        UUID recipientId = createUser();
        UUID secondRequesterId = createUser();
        UUID thirdRequesterId = createUser();
        UUID firstId = uuid(1);
        UUID secondId = uuid(2);
        UUID thirdId = uuid(3);
        persistRequest(FriendRequest.create(
                thirdId,
                requesterId,
                recipientId,
                CREATED_AT
        ));
        persistRequest(FriendRequest.create(
                firstId,
                secondRequesterId,
                recipientId,
                CREATED_AT
        ));
        persistRequest(FriendRequest.create(
                secondId,
                thirdRequesterId,
                recipientId,
                CREATED_AT
        ));

        Slice<FriendRequest> result = inTransaction(
                () -> friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(0, 10)
                )
        );

        assertThat(result.getContent())
                .extracting(FriendRequest::getId)
                .containsExactly(firstId, secondId, thirdId);
    }

    @Test
    void pendingLists_orderIncomingAndOutgoingByCreatedAtDescending() {
        UUID centralUserId = createUser();
        UUID firstOtherUserId = createUser();
        UUID secondOtherUserId = createUser();
        UUID thirdOtherUserId = createUser();
        UUID firstOutgoingUserId = createUser();
        UUID secondOutgoingUserId = createUser();
        UUID thirdOutgoingUserId = createUser();
        FriendRequest oldestIncoming = persistRequest(FriendRequest.create(
                uuid(1),
                firstOtherUserId,
                centralUserId,
                CREATED_AT
        ));
        FriendRequest newestIncoming = persistRequest(FriendRequest.create(
                uuid(3),
                secondOtherUserId,
                centralUserId,
                CREATED_AT.plusSeconds(2)
        ));
        FriendRequest middleIncoming = persistRequest(FriendRequest.create(
                uuid(2),
                thirdOtherUserId,
                centralUserId,
                CREATED_AT.plusSeconds(1)
        ));
        FriendRequest oldestOutgoing = persistRequest(FriendRequest.create(
                uuid(11),
                centralUserId,
                firstOutgoingUserId,
                CREATED_AT
        ));
        FriendRequest newestOutgoing = persistRequest(FriendRequest.create(
                uuid(13),
                centralUserId,
                secondOutgoingUserId,
                CREATED_AT.plusSeconds(2)
        ));
        FriendRequest middleOutgoing = persistRequest(FriendRequest.create(
                uuid(12),
                centralUserId,
                thirdOutgoingUserId,
                CREATED_AT.plusSeconds(1)
        ));

        Slice<FriendRequest> incoming = inTransaction(
                () -> friendRequestRepository.findIncomingPending(
                        centralUserId,
                        PageRequest.of(0, 10)
                )
        );
        Slice<FriendRequest> outgoing = inTransaction(
                () -> friendRequestRepository.findOutgoingPending(
                        centralUserId,
                        PageRequest.of(0, 10)
                )
        );

        assertThat(incoming.getContent())
                .extracting(FriendRequest::getId)
                .containsExactly(
                        newestIncoming.getId(),
                        middleIncoming.getId(),
                        oldestIncoming.getId()
                );
        assertThat(outgoing.getContent())
                .extracting(FriendRequest::getId)
                .containsExactly(
                        newestOutgoing.getId(),
                        middleOutgoing.getId(),
                        oldestOutgoing.getId()
                );
    }

    @Test
    void pendingList_multiplePages_computesBoundariesAndHasNext() {
        UUID recipientId = createUser();
        List<UUID> requestIds = List.of(
                uuid(11),
                uuid(12),
                uuid(13),
                uuid(14),
                uuid(15)
        );
        for (UUID requestId : requestIds) {
            persistRequest(FriendRequest.create(
                    requestId,
                    createUser(),
                    recipientId,
                    CREATED_AT
            ));
        }

        Slice<FriendRequest> firstPage = inTransaction(
                () -> friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(0, 2)
                )
        );
        Slice<FriendRequest> secondPage = inTransaction(
                () -> friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(1, 2)
                )
        );
        Slice<FriendRequest> thirdPage = inTransaction(
                () -> friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(2, 2)
                )
        );

        assertSlice(firstPage, requestIds.subList(0, 2), true);
        assertSlice(secondPage, requestIds.subList(2, 4), true);
        assertSlice(thirdPage, requestIds.subList(4, 5), false);
    }

    @Test
    void pendingList_exactPageSizeAndEmptyResults_haveNoNextPage() {
        UUID recipientId = createUser();
        FriendRequest first = persistRequest(FriendRequest.create(
                uuid(21),
                createUser(),
                recipientId,
                CREATED_AT
        ));
        FriendRequest second = persistRequest(FriendRequest.create(
                uuid(22),
                createUser(),
                recipientId,
                CREATED_AT
        ));

        Slice<FriendRequest> exactPage = inTransaction(
                () -> friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(0, 2)
                )
        );
        Slice<FriendRequest> emptyPage = inTransaction(
                () -> friendRequestRepository.findIncomingPending(
                        createUser(),
                        PageRequest.of(0, 2)
                )
        );

        assertSlice(
                exactPage,
                List.of(first.getId(), second.getId()),
                false
        );
        assertThat(emptyPage.getContent()).isEmpty();
        assertThat(emptyPage.hasNext()).isFalse();
    }

    @Test
    void pendingList_invalidPagination_isRejected() {
        UUID recipientId = createUser();

        assertThatThrownBy(() ->
                friendRequestRepository.findIncomingPending(
                        recipientId,
                        null
                )
        ).isInstanceOf(NullPointerException.class)
                .hasMessage("pageable is required");
        assertInvalidPagination(() ->
                friendRequestRepository.findIncomingPending(
                        recipientId,
                        Pageable.unpaged()
                ),
                "pageable must be paged"
        );
        assertInvalidPagination(() ->
                friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(0, 2, Sort.by("createdAt"))
                ),
                "pageable sort is not supported"
        );
        assertInvalidPagination(() ->
                friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(Integer.MAX_VALUE, 2)
                ),
                "pageable offset exceeds the JPA limit"
        );
        assertInvalidPagination(() ->
                friendRequestRepository.findIncomingPending(
                        recipientId,
                        PageRequest.of(0, Integer.MAX_VALUE)
                ),
                "pageable size exceeds the JPA fetch limit"
        );
        assertInvalidPagination(() ->
                friendRequestRepository.findIncomingPending(
                        recipientId,
                        new TestPageable(-1, 2)
                ),
                "pageable offset must not be negative"
        );
        assertInvalidPagination(() ->
                friendRequestRepository.findIncomingPending(
                        recipientId,
                        new TestPageable(0, 0)
                ),
                "pageable size must be positive"
        );
    }

    @Test
    void findLatestDeclinedResolvedAt_selectsNewestExactDirectionOnly() {
        UUID requesterId = createUser();
        UUID recipientId = createUser();
        UUID unrelatedId = createUser();
        Instant firstDeclineAt = LATER;
        Instant latestDeclineAt = LATER.plusSeconds(60);
        Instant laterOtherStateAt = LATER.plusSeconds(120);

        persistTerminalRequest(
                requesterId,
                recipientId,
                FriendRequestStatus.DECLINED,
                firstDeclineAt
        );
        persistTerminalRequest(
                requesterId,
                recipientId,
                FriendRequestStatus.DECLINED,
                latestDeclineAt
        );
        persistTerminalRequest(
                recipientId,
                requesterId,
                FriendRequestStatus.DECLINED,
                laterOtherStateAt
        );
        persistTerminalRequest(
                requesterId,
                recipientId,
                FriendRequestStatus.ACCEPTED,
                laterOtherStateAt
        );
        persistTerminalRequest(
                requesterId,
                unrelatedId,
                FriendRequestStatus.DECLINED,
                laterOtherStateAt
        );

        Optional<Instant> result = inTransaction(
                () -> friendRequestRepository.findLatestDeclinedResolvedAt(
                        requesterId,
                        recipientId
                )
        );

        assertThat(result).contains(latestDeclineAt);
    }

    @Test
    void findLatestDeclinedResolvedAt_missingHistory_returnsEmpty() {
        Optional<Instant> result = inTransaction(
                () -> friendRequestRepository.findLatestDeclinedResolvedAt(
                        createUser(),
                        createUser()
                )
        );

        assertThat(result).isEmpty();
    }

    @Test
    void managedRequestTransition_persistsThroughDirtyCheckingWithoutSave() {
        FriendRequest request = persistRequest(newRequest(
                createUser(),
                createUser()
        ));

        inTransaction(() -> {
            FriendRequest managed = friendRequestRepository.findById(
                    request.getId()
            ).orElseThrow();
            managed.decline(LATER);
            friendRequestRepository.flush();
        });

        FriendRequest reloaded = inTransaction(
                () -> friendRequestRepository.findById(
                        request.getId()
                ).orElseThrow()
        );
        assertThat(reloaded.getStatus())
                .isEqualTo(FriendRequestStatus.DECLINED);
        assertThat(reloaded.getResolvedAt()).isEqualTo(LATER);
    }

    @Test
    void findPendingParticipants_preservesDirectionAndUsesOneScalarStatement() {
        UUID viewerId = createUser();
        UUID outgoingId = createUser();
        UUID incomingId = createUser();
        UUID terminalId = createUser();
        UUID unrelatedId = createUser();
        UUID excludedPendingId = createUser();
        persistRequest(newRequest(viewerId, outgoingId));
        persistRequest(newRequest(incomingId, viewerId));
        persistTerminalRequest(
                viewerId,
                terminalId,
                FriendRequestStatus.DECLINED,
                LATER
        );
        persistRequest(newRequest(unrelatedId, terminalId));
        persistRequest(newRequest(viewerId, excludedPendingId));
        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        List<FriendRequestParticipants> result = inTransaction(() -> {
            entityManager.clear();
            List<FriendRequestParticipants> rows = friendRequestRepository
                    .findPendingParticipants(
                            viewerId,
                            List.of(outgoingId, incomingId, terminalId)
                    );
            assertThat(entityManager.unwrap(Session.class)
                    .getStatistics().getEntityCount()).isZero();
            return rows;
        });

        assertThat(result).containsExactlyInAnyOrder(
                new FriendRequestParticipants(viewerId, outgoingId),
                new FriendRequestParticipants(incomingId, viewerId)
        );
        assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
        assertThat(statistics.getEntityLoadCount()).isZero();
    }

    @Test
    void findPendingParticipants_emptyAndInvalidInputsAreRejectedWithoutSql() {
        UUID viewerId = createUser();
        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        assertThat(inTransaction(() -> friendRequestRepository
                .findPendingParticipants(viewerId, List.of()))).isEmpty();
        assertThat(statistics.getPrepareStatementCount()).isZero();
        assertThatThrownBy(() -> friendRequestRepository
                .findPendingParticipants(null, List.of(viewerId)))
                .isInstanceOfAny(
                        NullPointerException.class,
                        InvalidDataAccessApiUsageException.class
                );
        assertThatThrownBy(() -> friendRequestRepository
                .findPendingParticipants(viewerId, null))
                .isInstanceOfAny(
                        NullPointerException.class,
                        InvalidDataAccessApiUsageException.class
                );
        assertThatThrownBy(() -> friendRequestRepository
                .findPendingParticipants(
                        viewerId,
                        java.util.Arrays.asList(viewerId, null)
                )).isInstanceOfAny(
                        NullPointerException.class,
                        InvalidDataAccessApiUsageException.class
                );
        assertThatThrownBy(() -> friendRequestRepository
                .findPendingParticipants(
                        viewerId,
                        java.util.stream.IntStream.range(0, 51)
                                .mapToObj(ignored -> UUID.randomUUID())
                                .toList()
                )).isInstanceOfAny(
                        IllegalArgumentException.class,
                        InvalidDataAccessApiUsageException.class
                );
    }

    @Test
    void findVisiblePending_filtersEligibilityBlocksAndTerminalsBeforePaginationWithSingleStatement() {
        UUID actorId = createSocialUser(true, true, "actor_repo");
        UUID olderVisibleId = createSocialUser(true, true, "older_vis");
        UUID newerVisibleId = createSocialUser(true, true, "newer_vis");
        UUID outgoingRecipientId = createSocialUser(true, true, "outgoing_vis");
        UUID tieFirstId = createSocialUser(true, true, "tie_first");
        UUID tieSecondId = createSocialUser(true, true, "tie_second");
        UUID unverifiedId = createSocialUser(false, true, "unverified_cp");
        UUID profilelessId = createSocialUser(true, false, null);
        UUID actorBlockedId = createSocialUser(true, true, "actor_blocked");
        UUID blockedActorId = createSocialUser(true, true, "blocked_actor");
        UUID thirdPartyId = createSocialUser(true, true, "third_party");

        FriendRequest olderIncoming = persistRequest(FriendRequest.create(
                uuid(100), olderVisibleId, actorId, CREATED_AT
        ));
        FriendRequest tieSecondIncoming = persistRequest(FriendRequest.create(
                uuid(202), tieSecondId, actorId, CREATED_AT.plusSeconds(10)
        ));
        FriendRequest tieFirstIncoming = persistRequest(FriendRequest.create(
                uuid(201), tieFirstId, actorId, CREATED_AT.plusSeconds(10)
        ));
        FriendRequest newerIncoming = persistRequest(FriendRequest.create(
                uuid(300), newerVisibleId, actorId, CREATED_AT.plusSeconds(20)
        ));
        persistRequest(FriendRequest.create(
                uuid(400), unverifiedId, actorId, CREATED_AT.plusSeconds(30)
        ));
        persistRequest(FriendRequest.create(
                uuid(401), profilelessId, actorId, CREATED_AT.plusSeconds(31)
        ));
        FriendRequest inconsistentActorBlocked = persistRequest(FriendRequest.create(
                uuid(402), actorBlockedId, actorId, CREATED_AT.plusSeconds(32)
        ));
        persistRequest(FriendRequest.create(
                uuid(403), blockedActorId, actorId, CREATED_AT.plusSeconds(33)
        ));
        persistTerminalRequest(
                createSocialUser(true, true, "accepted_cp"),
                actorId,
                FriendRequestStatus.ACCEPTED,
                LATER
        );
        FriendRequest outgoing = persistRequest(FriendRequest.create(
                uuid(500), actorId, outgoingRecipientId, CREATED_AT.plusSeconds(40)
        ));
        insertBlock(actorId, actorBlockedId);
        insertBlock(blockedActorId, actorId);
        insertBlock(thirdPartyId, newerVisibleId);

        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        Slice<PendingFriendRequestCandidate> firstPage = inTransaction(() ->
                friendRequestRepository.findVisibleIncomingPending(
                        actorId,
                        PageRequest.of(0, 2)
                )
        );
        long firstPageStatements = statistics.getPrepareStatementCount();
        long entityLoads = statistics.getEntityLoadCount();

        Slice<PendingFriendRequestCandidate> secondPage = inTransaction(() ->
                friendRequestRepository.findVisibleIncomingPending(
                        actorId,
                        PageRequest.of(1, 2)
                )
        );
        Slice<PendingFriendRequestCandidate> outgoingPage = inTransaction(() ->
                friendRequestRepository.findVisibleOutgoingPending(
                        actorId,
                        PageRequest.of(0, 2)
                )
        );

        assertThat(firstPage.getContent()).containsExactly(
                new PendingFriendRequestCandidate(
                        newerIncoming.getId(),
                        newerVisibleId,
                        CREATED_AT.plusSeconds(20)
                ),
                new PendingFriendRequestCandidate(
                        tieFirstIncoming.getId(),
                        tieFirstId,
                        CREATED_AT.plusSeconds(10)
                )
        );
        assertThat(firstPage.hasNext()).isTrue();
        assertThat(secondPage.getContent()).containsExactly(
                new PendingFriendRequestCandidate(
                        tieSecondIncoming.getId(),
                        tieSecondId,
                        CREATED_AT.plusSeconds(10)
                ),
                new PendingFriendRequestCandidate(
                        olderIncoming.getId(),
                        olderVisibleId,
                        CREATED_AT
                )
        );
        assertThat(secondPage.hasNext()).isFalse();
        assertThat(outgoingPage.getContent()).containsExactly(
                new PendingFriendRequestCandidate(
                        outgoing.getId(),
                        outgoingRecipientId,
                        CREATED_AT.plusSeconds(40)
                )
        );
        assertThat(outgoingPage.hasNext()).isFalse();
        assertThat(firstPageStatements).isEqualTo(1);
        assertThat(entityLoads).isZero();
        assertThat(jdbcClient.sql(
                "SELECT status FROM friend_requests WHERE id = :id"
        ).param("id", inconsistentActorBlocked.getId())
                .query(String.class).single()).isEqualTo("PENDING");
    }

    @Test
    void findVisiblePending_invalidPaginationIsRejected() {
        UUID actorId = createSocialUser(true, true, "page_actor");

        assertThatThrownBy(() ->
                friendRequestRepository.findVisibleIncomingPending(actorId, null)
        ).isInstanceOf(NullPointerException.class)
                .hasMessage("pageable is required");
        assertInvalidPagination(() ->
                friendRequestRepository.findVisibleOutgoingPending(
                        actorId,
                        Pageable.unpaged()
                ),
                "pageable must be paged"
        );
        assertInvalidPagination(() ->
                friendRequestRepository.findVisibleIncomingPending(
                        actorId,
                        PageRequest.of(0, 2, Sort.by("createdAt"))
                ),
                "pageable sort is not supported"
        );
    }

    private UUID createUser() {
        UUID userId = UUID.randomUUID();

        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name)
                VALUES
                    (:id, :email, :passwordHash, :displayName)
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", "Test User")
                .update();

        createdUserIds.add(userId);
        return userId;
    }

    private UUID createSocialUser(
            boolean verified,
            boolean onboarded,
            String username
    ) {
        UUID userId = UUID.randomUUID();
        OffsetDateTime timestamp = CREATED_AT.atOffset(ZoneOffset.UTC);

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
                .param("displayName", "Test User")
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

    private void insertBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", CREATED_AT.atOffset(ZoneOffset.UTC))
                .update();
    }

    private FriendRequest newRequest(UUID requesterId, UUID recipientId) {
        return FriendRequest.create(
                UUID.randomUUID(),
                requesterId,
                recipientId,
                CREATED_AT
        );
    }

    private FriendRequest persistRequest(FriendRequest request) {
        inTransaction(() -> {
            friendRequestRepository.persist(request);
            friendRequestRepository.flush();
        });
        return request;
    }

    private FriendRequest persistTerminalRequest(
            UUID requesterId,
            UUID recipientId,
            FriendRequestStatus status,
            Instant resolvedAt
    ) {
        FriendRequest request = newRequest(requesterId, recipientId);
        switch (status) {
            case ACCEPTED -> request.accept(resolvedAt);
            case DECLINED -> request.decline(resolvedAt);
            case CANCELLED -> request.cancel(resolvedAt);
            case BLOCKED -> request.markBlocked(resolvedAt);
            case PENDING -> throw new IllegalArgumentException(
                    "Terminal status is required"
            );
        }
        return persistRequest(request);
    }

    private long requestCountForPair(UUID firstUserId, UUID secondUserId) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friend_requests
                WHERE (requester_id = :firstUserId
                       AND recipient_id = :secondUserId)
                   OR (requester_id = :secondUserId
                       AND recipient_id = :firstUserId)
                """)
                .param("firstUserId", firstUserId)
                .param("secondUserId", secondUserId)
                .query(Long.class)
                .single();
    }

    private void assertSlice(
            Slice<FriendRequest> slice,
            List<UUID> expectedIds,
            boolean hasNext
    ) {
        assertThat(slice.getContent())
                .extracting(FriendRequest::getId)
                .containsExactlyElementsOf(expectedIds);
        assertThat(slice.hasNext()).isEqualTo(hasNext);
        assertThat(slice.getNumberOfElements()).isEqualTo(expectedIds.size());
    }

    private void assertInvalidPagination(
            Runnable operation,
            String message
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasMessage(message)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    private UUID uuid(long value) {
        return new UUID(0L, value);
    }

    private record TestPageable(long offset, int pageSize)
            implements Pageable {

        @Override
        public int getPageNumber() {
            return 0;
        }

        @Override
        public int getPageSize() {
            return pageSize;
        }

        @Override
        public long getOffset() {
            return offset;
        }

        @Override
        public Sort getSort() {
            return Sort.unsorted();
        }

        @Override
        public Pageable next() {
            return this;
        }

        @Override
        public Pageable previousOrFirst() {
            return this;
        }

        @Override
        public Pageable first() {
            return this;
        }

        @Override
        public Pageable withPage(int pageNumber) {
            return this;
        }

        @Override
        public boolean hasPrevious() {
            return false;
        }
    }

    private void assertUniqueViolation(
            Throwable failure,
            String constraintName
    ) {
        assertThat(failure).isNotNull();
        PSQLException postgresException = findPostgresException(failure);
        assertThat(postgresException.getSQLState()).isEqualTo("23505");
        assertThat(postgresException.getServerErrorMessage()).isNotNull();
        assertThat(postgresException.getServerErrorMessage().getConstraint())
                .isEqualTo(constraintName);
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

    private <T> T inTransaction(Supplier<T> operation) {
        return transactionTemplate.execute(status -> operation.get());
    }

    private void inTransaction(Runnable operation) {
        transactionTemplate.executeWithoutResult(status -> operation.run());
    }
}
