package com.ping.backend.repository;

import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.FriendshipEndReason;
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

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
class FriendshipRepositoryIntegrationTest {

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
    private FriendshipRepository friendshipRepository;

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
        assertThat(friendshipRepository)
                .isInstanceOf(FriendshipCommands.class)
                .isInstanceOf(FriendshipQueries.class);
    }

    @Test
    void persist_newFriendship_insertsAssignedIdAndManagesEntity() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        Friendship friendship = newFriendship(firstUserId, secondUserId);
        UserPair pair = UserPair.of(firstUserId, secondUserId);

        inTransaction(() -> {
            friendshipRepository.persist(friendship);
            assertThat(entityManager.contains(friendship)).isTrue();
            friendshipRepository.flush();
            entityManager.clear();

            Friendship reloaded = entityManager.find(
                    Friendship.class,
                    friendship.getId()
            );
            assertThat(reloaded).isNotNull();
            assertThat(reloaded.getUserLowId()).isEqualTo(pair.lowId());
            assertThat(reloaded.getUserHighId()).isEqualTo(pair.highId());
            assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
            assertThat(reloaded.getEndedAt()).isNull();
            assertThat(reloaded.getEndedBy()).isNull();
            assertThat(reloaded.getEndReason()).isNull();
        });
    }

    @Test
    void persist_withoutActiveTransaction_isRejected() {
        Friendship friendship = newFriendship(createUser(), createUser());

        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive()).isFalse();
        assertThatThrownBy(() -> friendshipRepository.persist(friendship))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(TransactionRequiredException.class);
    }

    @Test
    void persist_duplicateId_rejectsInsertWithoutOverwritingHistory() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        Friendship original = newFriendship(firstUserId, secondUserId);
        original.end(
                firstUserId,
                FriendshipEndReason.UNFRIENDED,
                LATER
        );
        persistFriendship(original);

        Friendship duplicate = Friendship.create(
                original.getId(),
                createUser(),
                createUser(),
                LATER
        );
        Throwable failure = catchThrowable(() -> inTransaction(() -> {
            friendshipRepository.persist(duplicate);
            friendshipRepository.flush();
        }));

        assertUniqueViolation(failure, "pk_friendships");
        Friendship reloaded = inTransaction(
                () -> friendshipRepository.findById(
                        original.getId()
                ).orElseThrow()
        );
        assertThat(reloaded.getUserLowId())
                .isEqualTo(original.getUserLowId());
        assertThat(reloaded.getUserHighId())
                .isEqualTo(original.getUserHighId());
        assertThat(reloaded.getEndedAt()).isEqualTo(LATER);
        assertThat(reloaded.getEndedBy()).isEqualTo(firstUserId);
        assertThat(reloaded.getEndReason())
                .isEqualTo(FriendshipEndReason.UNFRIENDED);
    }

    @Test
    void persist_duplicateActivePair_rejectsBothConstructionOrders() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        Friendship original = persistFriendship(newFriendship(
                firstUserId,
                secondUserId
        ));

        Friendship sameOrder = newFriendship(firstUserId, secondUserId);
        assertUniqueViolation(persistFailure(sameOrder),
                "uq_friendships_active_pair");

        Friendship reverseOrder = newFriendship(secondUserId, firstUserId);
        assertUniqueViolation(persistFailure(reverseOrder),
                "uq_friendships_active_pair");

        assertThat(inTransaction(() -> friendshipRepository.findActiveByPair(
                UserPair.of(firstUserId, secondUserId)
        ))).map(Friendship::getId).contains(original.getId());
    }

    @Test
    void findActiveByPair_findsCanonicalPairAndExcludesUnrelatedRows() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        Friendship expected = persistFriendship(newFriendship(
                firstUserId,
                secondUserId
        ));
        UUID unrelatedUserId = createUser();
        persistFriendship(newFriendship(unrelatedUserId, createUser()));

        inTransaction(() -> {
            assertThat(friendshipRepository.findActiveByPair(
                    UserPair.of(secondUserId, firstUserId)
            )).map(Friendship::getId).contains(expected.getId());
            assertThat(friendshipRepository.findActiveByPair(
                    UserPair.of(firstUserId, unrelatedUserId)
            )).isEmpty();
        });
    }

    @Test
    void findActiveByPair_handlesUnsignedUuidCanonicalOrdering() {
        UUID unsignedLow = UUID.fromString(
                "7fffffff-ffff-ffff-ffff-ffffffffffff"
        );
        UUID unsignedHigh = UUID.fromString(
                "80000000-0000-0000-0000-000000000000"
        );
        createUser(unsignedLow);
        createUser(unsignedHigh);
        Friendship friendship = persistFriendship(newFriendship(
                unsignedHigh,
                unsignedLow
        ));

        Optional<Friendship> result = inTransaction(
                () -> friendshipRepository.findActiveByPair(
                        UserPair.of(unsignedHigh, unsignedLow)
                )
        );

        assertThat(result).map(Friendship::getId)
                .contains(friendship.getId());
        assertThat(friendship.getUserLowId()).isEqualTo(unsignedLow);
        assertThat(friendship.getUserHighId()).isEqualTo(unsignedHigh);
    }

    @Test
    void activePairQueries_excludeHistoryAndSelectCurrentLifecycle() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        Friendship historical = newFriendship(firstUserId, secondUserId);
        historical.end(
                secondUserId,
                FriendshipEndReason.BLOCKED,
                LATER
        );
        persistFriendship(historical);
        UserPair pair = UserPair.of(firstUserId, secondUserId);

        inTransaction(() -> {
            assertThat(friendshipRepository.findActiveByPair(pair)).isEmpty();
            assertThat(friendshipRepository.existsActiveByPair(pair)).isFalse();
        });

        Friendship active = persistFriendship(Friendship.create(
                UUID.randomUUID(),
                firstUserId,
                secondUserId,
                LATER.plusSeconds(1)
        ));
        inTransaction(() -> {
            assertThat(friendshipRepository.findActiveByPair(pair))
                    .map(Friendship::getId)
                    .contains(active.getId());
            assertThat(friendshipRepository.existsActiveByPair(pair)).isTrue();
        });
    }

    @Test
    void existsActiveByPair_usesScalarQueryWithoutManagingEntity() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        persistFriendship(newFriendship(firstUserId, secondUserId));

        inTransaction(() -> {
            Session session = entityManager.unwrap(Session.class);
            assertThat(session.getStatistics().getEntityCount()).isZero();
            assertThat(friendshipRepository.existsActiveByPair(
                    UserPair.of(firstUserId, secondUserId)
            )).isTrue();
            assertThat(session.getStatistics().getEntityCount()).isZero();
        });
    }

    @Test
    void existsCreatedAtOrAfter_creationBeforeThresholdDoesNotMatch() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        persistFriendship(Friendship.create(
                UUID.randomUUID(),
                firstUserId,
                secondUserId,
                CREATED_AT
        ));

        assertThat(inTransaction(() ->
                friendshipRepository.existsCreatedAtOrAfter(
                        UserPair.of(firstUserId, secondUserId),
                        LATER
                )
        )).isFalse();
    }

    @Test
    void existsCreatedAtOrAfter_creationExactlyAtThresholdMatches() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        persistFriendship(Friendship.create(
                UUID.randomUUID(),
                firstUserId,
                secondUserId,
                LATER
        ));

        inTransaction(() -> {
            Session session = entityManager.unwrap(Session.class);
            assertThat(session.getStatistics().getEntityCount()).isZero();
            assertThat(friendshipRepository.existsCreatedAtOrAfter(
                        UserPair.of(firstUserId, secondUserId),
                        LATER
            )).isTrue();
            assertThat(session.getStatistics().getEntityCount()).isZero();
        });
    }

    @Test
    void existsCreatedAtOrAfter_creationAfterThresholdMatches() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        persistFriendship(Friendship.create(
                UUID.randomUUID(),
                firstUserId,
                secondUserId,
                LATER.plusSeconds(1)
        ));

        assertThat(inTransaction(() ->
                friendshipRepository.existsCreatedAtOrAfter(
                        UserPair.of(firstUserId, secondUserId),
                        LATER
                )
        )).isTrue();
    }

    @Test
    void existsCreatedAtOrAfter_includesEndedFriendship() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        Friendship ended = Friendship.create(
                UUID.randomUUID(),
                firstUserId,
                secondUserId,
                CREATED_AT
        );
        ended.end(firstUserId, FriendshipEndReason.UNFRIENDED, LATER);
        persistFriendship(ended);

        assertThat(inTransaction(() ->
                friendshipRepository.existsCreatedAtOrAfter(
                        UserPair.of(firstUserId, secondUserId),
                        CREATED_AT
                )
        )).isTrue();
    }

    @Test
    void existsCreatedAtOrAfter_excludesUnrelatedPairAndRemainsScalar() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        persistFriendship(Friendship.create(
                UUID.randomUUID(),
                createUser(),
                createUser(),
                LATER
        ));

        inTransaction(() -> {
            Session session = entityManager.unwrap(Session.class);
            assertThat(session.getStatistics().getEntityCount()).isZero();
            assertThat(friendshipRepository.existsCreatedAtOrAfter(
                    UserPair.of(firstUserId, secondUserId),
                    CREATED_AT
            )).isFalse();
            assertThat(session.getStatistics().getEntityCount()).isZero();
        });
    }

    @Test
    void existsCreatedAtOrAfter_rejectsRequiredNullArguments() {
        UserPair pair = UserPair.of(UUID.randomUUID(), UUID.randomUUID());

        assertThatThrownBy(() ->
                friendshipRepository.existsCreatedAtOrAfter(null, CREATED_AT)
        ).isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() ->
                friendshipRepository.existsCreatedAtOrAfter(pair, null)
        ).isInstanceOf(NullPointerException.class);
    }

    @Test
    void findActiveForUser_includesBothPairPositionsAndExcludesHistory() {
        UUID centralUserId = createUser(UUID.fromString(
                "80000000-0000-0000-0000-000000000010"
        ));
        UUID lowerUserId = createUser(UUID.fromString(
                "00000000-0000-0000-0000-000000000010"
        ));
        UUID higherUserId = createUser(UUID.fromString(
                "f0000000-0000-0000-0000-000000000010"
        ));
        Friendship centralAsHigh = persistFriendship(newFriendship(
                lowerUserId,
                centralUserId
        ));
        Friendship centralAsLow = persistFriendship(newFriendship(
                higherUserId,
                centralUserId
        ));
        Friendship historical = Friendship.create(
                UUID.randomUUID(),
                centralUserId,
                createUser(),
                CREATED_AT
        );
        historical.end(
                centralUserId,
                FriendshipEndReason.UNFRIENDED,
                LATER
        );
        persistFriendship(historical);
        Friendship unrelated = persistFriendship(newFriendship(
                createUser(),
                createUser()
        ));

        Slice<Friendship> result = inTransaction(
                () -> friendshipRepository.findActiveForUser(
                        centralUserId,
                        PageRequest.of(0, 10)
                )
        );

        assertThat(result.getContent())
                .extracting(Friendship::getId)
                .containsExactlyInAnyOrder(
                        centralAsHigh.getId(),
                        centralAsLow.getId()
                )
                .doesNotContain(historical.getId(), unrelated.getId());
    }

    @Test
    void findActiveForUser_ordersByCreatedAtDescendingThenIdAscending() {
        UUID userId = createUser();
        Friendship oldest = persistFriendship(Friendship.create(
                uuid(1), userId, createUser(), CREATED_AT
        ));
        Friendship newestFirst = persistFriendship(Friendship.create(
                uuid(2), userId, createUser(), CREATED_AT.plusSeconds(1)
        ));
        Friendship newestSecond = persistFriendship(Friendship.create(
                uuid(3), userId, createUser(), CREATED_AT.plusSeconds(1)
        ));

        Slice<Friendship> result = inTransaction(
                () -> friendshipRepository.findActiveForUser(
                        userId,
                        PageRequest.of(0, 10)
                )
        );

        assertThat(result.getContent())
                .extracting(Friendship::getId)
                .containsExactly(
                        newestFirst.getId(),
                        newestSecond.getId(),
                        oldest.getId()
                );
    }

    @Test
    void findActiveForUser_multiplePages_computesBoundariesAndHasNext() {
        UUID userId = createUser();
        List<UUID> friendshipIds = List.of(
                uuid(11), uuid(12), uuid(13), uuid(14), uuid(15)
        );
        for (UUID friendshipId : friendshipIds) {
            persistFriendship(Friendship.create(
                    friendshipId,
                    userId,
                    createUser(),
                    CREATED_AT
            ));
        }

        Slice<Friendship> firstPage = activePage(userId, 0, 2);
        Slice<Friendship> secondPage = activePage(userId, 1, 2);
        Slice<Friendship> thirdPage = activePage(userId, 2, 2);

        assertSlice(firstPage, friendshipIds.subList(0, 2), true);
        assertSlice(secondPage, friendshipIds.subList(2, 4), true);
        assertSlice(thirdPage, friendshipIds.subList(4, 5), false);
    }

    @Test
    void findActiveForUser_exactPageSizeAndEmptyResult_haveNoNextPage() {
        UUID userId = createUser();
        Friendship first = persistFriendship(Friendship.create(
                uuid(21), userId, createUser(), CREATED_AT
        ));
        Friendship second = persistFriendship(Friendship.create(
                uuid(22), userId, createUser(), CREATED_AT
        ));

        assertSlice(
                activePage(userId, 0, 2),
                List.of(first.getId(), second.getId()),
                false
        );
        Slice<Friendship> empty = activePage(createUser(), 0, 2);
        assertThat(empty.getContent()).isEmpty();
        assertThat(empty.hasNext()).isFalse();
    }

    @Test
    void findActiveForUser_rejectsUnsupportedPagination() {
        UUID userId = createUser();

        assertThatThrownBy(() -> friendshipRepository.findActiveForUser(
                userId,
                null
        )).isInstanceOf(NullPointerException.class);
        assertInvalidPagination(userId, Pageable.unpaged());
        assertInvalidPagination(userId, PageRequest.of(
                0,
                2,
                Sort.by("createdAt")
        ));
        assertInvalidPagination(userId, new TestPageable(-1, 2));
        assertInvalidPagination(userId, new TestPageable(0, 0));
        assertInvalidPagination(userId, new TestPageable(
                (long) Integer.MAX_VALUE + 1,
                2
        ));
        assertInvalidPagination(userId, new TestPageable(
                0,
                Integer.MAX_VALUE
        ));
    }

    @Test
    void findActiveFriendUserIdsWithProfile_projectsBothPairPositions() {
        UUID ownerId = createUser(UUID.fromString(
                "80000000-0000-0000-0000-000000000030"
        ));
        UUID lowerFriendId = createUser(UUID.fromString(
                "00000000-0000-0000-0000-000000000030"
        ));
        UUID higherFriendId = createUser(UUID.fromString(
                "f0000000-0000-0000-0000-000000000030"
        ));
        createProfile(lowerFriendId, "lower_friend");
        createProfile(higherFriendId, "higher_friend");
        persistFriendship(Friendship.create(
                uuid(31), lowerFriendId, ownerId, CREATED_AT
        ));
        persistFriendship(Friendship.create(
                uuid(32), ownerId, higherFriendId, LATER
        ));

        Slice<UUID> result = activeFriendIdPage(ownerId, 0, 10);

        assertThat(result.getContent())
                .containsExactly(higherFriendId, lowerFriendId)
                .doesNotContain(ownerId);
        assertThat(result.hasNext()).isFalse();
    }

    @Test
    void findActiveFriendUserIdsWithProfile_filtersBeforePagination() {
        UUID ownerId = createUser();
        UUID newestWithoutProfile = createUser();
        UUID newestWithProfile = createUser();
        UUID middleWithoutProfile = createUser();
        UUID middleWithProfile = createUser();
        UUID oldestWithProfile = createUser();
        createProfile(newestWithProfile, "newest_profile");
        createProfile(middleWithProfile, "middle_profile");
        createProfile(oldestWithProfile, "oldest_profile");
        persistFriendship(Friendship.create(
                uuid(41), ownerId, newestWithoutProfile,
                CREATED_AT.plusSeconds(5)
        ));
        persistFriendship(Friendship.create(
                uuid(42), ownerId, newestWithProfile,
                CREATED_AT.plusSeconds(4)
        ));
        persistFriendship(Friendship.create(
                uuid(43), ownerId, middleWithoutProfile,
                CREATED_AT.plusSeconds(3)
        ));
        persistFriendship(Friendship.create(
                uuid(44), ownerId, middleWithProfile,
                CREATED_AT.plusSeconds(2)
        ));
        persistFriendship(Friendship.create(
                uuid(45), ownerId, oldestWithProfile,
                CREATED_AT.plusSeconds(1)
        ));

        Slice<UUID> first = activeFriendIdPage(ownerId, 0, 2);
        Slice<UUID> second = activeFriendIdPage(ownerId, 1, 2);

        assertThat(first.getContent())
                .containsExactly(newestWithProfile, middleWithProfile);
        assertThat(first.hasNext()).isTrue();
        assertThat(second.getContent()).containsExactly(oldestWithProfile);
        assertThat(second.hasNext()).isFalse();
    }

    @Test
    void findActiveFriendUserIdsWithProfile_excludesHistoryAndUnrelatedRows() {
        UUID ownerId = createUser();
        UUID activeFriendId = createUser();
        UUID historicalFriendId = createUser();
        UUID unrelatedFirstId = createUser();
        UUID unrelatedSecondId = createUser();
        createProfile(activeFriendId, "active_profile");
        createProfile(historicalFriendId, "historical_profile");
        createProfile(unrelatedFirstId, "unrelated_first");
        createProfile(unrelatedSecondId, "unrelated_second");
        persistFriendship(Friendship.create(
                uuid(51), ownerId, activeFriendId, CREATED_AT
        ));
        Friendship historical = Friendship.create(
                uuid(52), ownerId, historicalFriendId, LATER
        );
        historical.end(ownerId, FriendshipEndReason.UNFRIENDED,
                LATER.plusSeconds(1));
        persistFriendship(historical);
        persistFriendship(Friendship.create(
                uuid(53), unrelatedFirstId, unrelatedSecondId, LATER
        ));

        Slice<UUID> result = activeFriendIdPage(ownerId, 0, 10);

        assertThat(result.getContent()).containsExactly(activeFriendId);
    }

    @Test
    void findActiveFriendUserIdsWithProfile_ordersByTimestampThenId() {
        UUID ownerId = createUser();
        UUID oldestFriendId = createUser();
        UUID tiedFirstFriendId = createUser();
        UUID tiedSecondFriendId = createUser();
        createProfile(oldestFriendId, "oldest_friend");
        createProfile(tiedFirstFriendId, "tied_first");
        createProfile(tiedSecondFriendId, "tied_second");
        persistFriendship(Friendship.create(
                uuid(60), ownerId, oldestFriendId, CREATED_AT
        ));
        persistFriendship(Friendship.create(
                uuid(61), ownerId, tiedFirstFriendId, LATER
        ));
        persistFriendship(Friendship.create(
                uuid(62), ownerId, tiedSecondFriendId, LATER
        ));

        Slice<UUID> result = activeFriendIdPage(ownerId, 0, 10);

        assertThat(result.getContent()).containsExactly(
                tiedFirstFriendId,
                tiedSecondFriendId,
                oldestFriendId
        );
    }

    @Test
    void findActiveFriendUserIdsWithProfile_exactEmptyAndScalarBehavior() {
        UUID ownerId = createUser();
        UUID firstFriendId = createUser();
        UUID secondFriendId = createUser();
        createProfile(firstFriendId, "scalar_first");
        createProfile(secondFriendId, "scalar_second");
        persistFriendship(Friendship.create(
                uuid(71), ownerId, firstFriendId, CREATED_AT
        ));
        persistFriendship(Friendship.create(
                uuid(72), ownerId, secondFriendId, CREATED_AT
        ));

        inTransaction(() -> {
            Session session = entityManager.unwrap(Session.class);
            assertThat(session.getStatistics().getEntityCount()).isZero();
            Slice<UUID> exact = friendshipRepository
                    .findActiveFriendUserIdsWithProfile(
                            ownerId,
                            PageRequest.of(0, 2)
                    );
            assertThat(exact.getContent())
                    .containsExactly(firstFriendId, secondFriendId);
            assertThat(exact.hasNext()).isFalse();
            assertThat(session.getStatistics().getEntityCount()).isZero();
        });

        Slice<UUID> empty = activeFriendIdPage(createUser(), 0, 2);
        assertThat(empty).isEmpty();
        assertThat(empty.hasNext()).isFalse();
    }

    @Test
    void findActiveFriendUserIdsWithProfile_rejectsUnsupportedPagination() {
        UUID ownerId = createUser();

        assertThatThrownBy(() -> friendshipRepository
                .findActiveFriendUserIdsWithProfile(ownerId, null))
                .isInstanceOf(NullPointerException.class);
        assertInvalidFriendIdPagination(ownerId, Pageable.unpaged());
        assertInvalidFriendIdPagination(ownerId, PageRequest.of(
                0, 2, Sort.by("createdAt")
        ));
        assertInvalidFriendIdPagination(
                ownerId,
                new TestPageable(-1, 2)
        );
        assertInvalidFriendIdPagination(
                ownerId,
                new TestPageable(0, 0)
        );
        assertInvalidFriendIdPagination(
                ownerId,
                new TestPageable((long) Integer.MAX_VALUE + 1, 2)
        );
        assertInvalidFriendIdPagination(
                ownerId,
                new TestPageable(0, Integer.MAX_VALUE)
        );
    }

    @Test
    void visibleFriendIds_filterProfilesBlocksHistoryAndUnrelatedRows() {
        UUID ownerId = createUser(UUID.fromString(
                "80000000-0000-0000-0000-000000000100"
        ));
        UUID viewerId = createUser(UUID.fromString(
                "00000000-0000-0000-0000-000000000100"
        ));
        UUID visibleId = createUser();
        UUID viewerBlocksId = createUser();
        UUID blocksViewerId = createUser();
        UUID missingProfileId = createUser();
        UUID historicalId = createUser();
        createProfile(viewerId, "privacy_viewer");
        createProfile(visibleId, "privacy_visible");
        createProfile(viewerBlocksId, "privacy_outgoing");
        createProfile(blocksViewerId, "privacy_incoming");
        createProfile(historicalId, "privacy_history");
        persistFriendship(Friendship.create(
                uuid(101), ownerId, viewerId, LATER.plusSeconds(5)
        ));
        persistFriendship(Friendship.create(
                uuid(102), ownerId, visibleId, LATER.plusSeconds(4)
        ));
        persistFriendship(Friendship.create(
                uuid(103), ownerId, viewerBlocksId, LATER.plusSeconds(3)
        ));
        persistFriendship(Friendship.create(
                uuid(104), ownerId, blocksViewerId, LATER.plusSeconds(2)
        ));
        persistFriendship(Friendship.create(
                uuid(105), ownerId, missingProfileId, LATER.plusSeconds(1)
        ));
        Friendship historical = Friendship.create(
                uuid(106), ownerId, historicalId, LATER
        );
        historical.end(ownerId, FriendshipEndReason.UNFRIENDED,
                LATER.plusSeconds(10));
        persistFriendship(historical);
        persistFriendship(Friendship.create(
                uuid(107), createUser(), createUser(), LATER
        ));
        insertBlock(viewerId, viewerBlocksId);
        insertBlock(blocksViewerId, viewerId);

        Slice<UUID> result = visibleFriendIdPage(
                ownerId, viewerId, 0, 10
        );

        assertThat(result.getContent())
                .containsExactly(viewerId, visibleId);
        assertThat(result.hasNext()).isFalse();
    }

    @Test
    void visibleFriendIds_filterBeforePaginationAndPreserveOrdering() {
        UUID ownerId = createUser();
        UUID viewerId = createUser();
        UUID hiddenNewestId = createUser();
        UUID firstVisibleId = createUser();
        UUID hiddenMiddleId = createUser();
        UUID tiedFirstId = createUser();
        UUID tiedSecondId = createUser();
        UUID oldestId = createUser();
        createProfile(hiddenNewestId, "hidden_newest");
        createProfile(firstVisibleId, "first_visible");
        createProfile(hiddenMiddleId, "hidden_middle");
        createProfile(tiedFirstId, "visible_tied_a");
        createProfile(tiedSecondId, "visible_tied_b");
        createProfile(oldestId, "visible_oldest");
        insertBlock(viewerId, hiddenNewestId);
        insertBlock(hiddenMiddleId, viewerId);
        persistFriendship(Friendship.create(
                uuid(110), ownerId, hiddenNewestId,
                CREATED_AT.plusSeconds(5)
        ));
        persistFriendship(Friendship.create(
                uuid(115), ownerId, firstVisibleId,
                CREATED_AT.plusSeconds(4)
        ));
        persistFriendship(Friendship.create(
                uuid(111), ownerId, hiddenMiddleId,
                CREATED_AT.plusSeconds(3)
        ));
        persistFriendship(Friendship.create(
                uuid(112), ownerId, tiedFirstId,
                CREATED_AT.plusSeconds(2)
        ));
        persistFriendship(Friendship.create(
                uuid(113), ownerId, tiedSecondId,
                CREATED_AT.plusSeconds(2)
        ));
        persistFriendship(Friendship.create(
                uuid(109), ownerId, oldestId,
                CREATED_AT
        ));

        Slice<UUID> first = visibleFriendIdPage(
                ownerId, viewerId, 0, 2
        );
        Slice<UUID> second = visibleFriendIdPage(
                ownerId, viewerId, 1, 2
        );

        assertThat(first.getContent())
                .containsExactly(firstVisibleId, tiedFirstId);
        assertThat(first.hasNext()).isTrue();
        assertThat(second.getContent())
                .containsExactly(tiedSecondId, oldestId);
        assertThat(second.hasNext()).isFalse();
    }

    @Test
    void visibleFriendCount_matchesVisibleListAndCanBeZero() {
        UUID ownerId = createUser();
        UUID viewerId = createUser();
        UUID visibleId = createUser();
        UUID blockedId = createUser();
        UUID missingProfileId = createUser();
        createProfile(viewerId, "count_viewer");
        createProfile(visibleId, "count_visible");
        createProfile(blockedId, "count_blocked");
        persistFriendship(Friendship.create(
                uuid(121), ownerId, viewerId, LATER
        ));
        persistFriendship(Friendship.create(
                uuid(122), ownerId, visibleId, LATER
        ));
        persistFriendship(Friendship.create(
                uuid(123), ownerId, blockedId, LATER
        ));
        persistFriendship(Friendship.create(
                uuid(124), ownerId, missingProfileId, LATER
        ));
        insertBlock(blockedId, viewerId);

        Slice<UUID> visible = visibleFriendIdPage(
                ownerId, viewerId, 0, 10
        );
        long count = inTransaction(() -> friendshipRepository
                .countVisibleActiveFriendUserIds(ownerId, viewerId));
        UUID emptyOwnerId = createUser();

        assertThat(count).isEqualTo(visible.getNumberOfElements());
        assertThat(count).isEqualTo(2L);
        assertThat(inTransaction(() -> friendshipRepository
                .countVisibleActiveFriendUserIds(
                        emptyOwnerId,
                        viewerId
                ))).isZero();
    }

    @Test
    void visibleFriendQueries_rejectRequiredNullAndInvalidPagination() {
        UUID ownerId = createUser();
        UUID viewerId = createUser();

        assertThatThrownBy(() -> friendshipRepository
                .findVisibleActiveFriendUserIds(
                        null, viewerId, PageRequest.of(0, 2)
                )).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> friendshipRepository
                .findVisibleActiveFriendUserIds(
                        ownerId, null, PageRequest.of(0, 2)
                )).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> friendshipRepository
                .countVisibleActiveFriendUserIds(null, viewerId))
                .isInstanceOf(NullPointerException.class);
        assertInvalidVisiblePagination(
                ownerId,
                viewerId,
                Pageable.unpaged()
        );
        assertInvalidVisiblePagination(
                ownerId,
                viewerId,
                PageRequest.of(0, 2, Sort.by("createdAt"))
        );
    }

    @Test
    void countActiveForUser_includesBothPositionsAndExcludesHistory() {
        UUID userId = createUser(UUID.fromString(
                "80000000-0000-0000-0000-000000000020"
        ));
        UUID activeLowerId = createUser(UUID.fromString(
                "00000000-0000-0000-0000-000000000020"
        ));
        UUID activeHigherId = createUser(UUID.fromString(
                "f0000000-0000-0000-0000-000000000020"
        ));
        UUID historicalLowerId = createUser(UUID.fromString(
                "00000000-0000-0000-0000-000000000021"
        ));
        UUID historicalHigherId = createUser(UUID.fromString(
                "f0000000-0000-0000-0000-000000000021"
        ));
        persistFriendship(newFriendship(activeLowerId, userId));
        persistFriendship(newFriendship(userId, activeHigherId));
        Friendship historicalAsHigh = newFriendship(
                historicalLowerId,
                userId
        );
        historicalAsHigh.end(
                userId,
                FriendshipEndReason.UNFRIENDED,
                LATER
        );
        persistFriendship(historicalAsHigh);
        Friendship historicalAsLow = newFriendship(
                userId,
                historicalHigherId
        );
        historicalAsLow.end(
                userId,
                FriendshipEndReason.BLOCKED,
                LATER
        );
        persistFriendship(historicalAsLow);
        persistFriendship(newFriendship(createUser(), createUser()));

        assertThat(inTransaction(
                () -> friendshipRepository.countActiveForUser(userId)
        )).isEqualTo(2L);
        assertThat(inTransaction(
                () -> friendshipRepository.countActiveForUser(createUser())
        )).isZero();
    }

    @Test
    void managedFriendshipEnd_persistsThroughDirtyChecking() {
        UUID firstUserId = createUser();
        Friendship original = persistFriendship(newFriendship(
                firstUserId,
                createUser()
        ));

        inTransaction(() -> {
            Friendship managed = friendshipRepository.findById(
                    original.getId()
            ).orElseThrow();
            managed.end(
                    firstUserId,
                    FriendshipEndReason.BLOCKED,
                    LATER
            );
            friendshipRepository.flush();
        });

        Friendship reloaded = inTransaction(
                () -> friendshipRepository.findById(
                        original.getId()
                ).orElseThrow()
        );
        assertThat(reloaded.getEndedAt()).isEqualTo(LATER);
        assertThat(reloaded.getEndedBy()).isEqualTo(firstUserId);
        assertThat(reloaded.getEndReason())
                .isEqualTo(FriendshipEndReason.BLOCKED);
    }

    @Test
    void explicitFlush_allowsReplacingActiveLifecycleInSameTransaction() {
        UUID firstUserId = createUser();
        UUID secondUserId = createUser();
        Friendship original = persistFriendship(newFriendship(
                firstUserId,
                secondUserId
        ));
        Friendship replacement = Friendship.create(
                UUID.randomUUID(),
                secondUserId,
                firstUserId,
                LATER.plusSeconds(1)
        );

        inTransaction(() -> {
            Friendship managed = friendshipRepository.findById(
                    original.getId()
            ).orElseThrow();
            managed.end(
                    firstUserId,
                    FriendshipEndReason.UNFRIENDED,
                    LATER
            );
            friendshipRepository.flush();
            friendshipRepository.persist(replacement);
            friendshipRepository.flush();

            assertThat(friendshipRepository.findActiveByPair(
                    UserPair.of(firstUserId, secondUserId)
            )).map(Friendship::getId).contains(replacement.getId());
        });

        assertThat(jdbcClient.sql("""
                SELECT count(*)
                FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                """)
                .param("lowId", replacement.getUserLowId())
                .param("highId", replacement.getUserHighId())
                .query(Long.class)
                .single()).isEqualTo(2L);
    }

    @Test
    void findActiveFriendIds_filtersInDatabaseAndUsesOneScalarStatement() {
        UUID viewerId = createUser(new UUID(0, 50));
        UUID lowPositionId = createUser(new UUID(0, 40));
        UUID highPositionId = createUser(new UUID(0, 60));
        UUID historicalId = createUser(new UUID(0, 70));
        UUID unrelatedId = createUser(new UUID(0, 80));
        UUID excludedActiveId = createUser(new UUID(0, 90));
        persistFriendship(newFriendship(viewerId, lowPositionId));
        persistFriendship(newFriendship(viewerId, highPositionId));
        Friendship historical = newFriendship(viewerId, historicalId);
        historical.end(viewerId, FriendshipEndReason.UNFRIENDED, LATER);
        persistFriendship(historical);
        persistFriendship(newFriendship(unrelatedId, historicalId));
        persistFriendship(newFriendship(viewerId, excludedActiveId));
        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        Set<UUID> result = inTransaction(() -> {
            entityManager.clear();
            Set<UUID> ids = friendshipRepository.findActiveFriendIds(
                    viewerId,
                    List.of(
                            lowPositionId,
                            highPositionId,
                            historicalId
                    )
            );
            assertThat(entityManager.unwrap(Session.class)
                    .getStatistics().getEntityCount()).isZero();
            return ids;
        });

        assertThat(result).containsExactlyInAnyOrder(
                lowPositionId,
                highPositionId
        );
        assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
        assertThat(statistics.getEntityLoadCount()).isZero();
    }

    @Test
    void findActiveFriendIds_emptyAndInvalidInputsAreRejectedWithoutSql() {
        UUID viewerId = createUser();
        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        assertThat(inTransaction(() -> friendshipRepository
                .findActiveFriendIds(viewerId, List.of()))).isEmpty();
        assertThat(statistics.getPrepareStatementCount()).isZero();
        assertThatThrownBy(() -> friendshipRepository.findActiveFriendIds(
                null,
                List.of(viewerId)
        )).isInstanceOfAny(
                NullPointerException.class,
                InvalidDataAccessApiUsageException.class
        );
        assertThatThrownBy(() -> friendshipRepository.findActiveFriendIds(
                viewerId,
                null
        )).isInstanceOfAny(
                NullPointerException.class,
                InvalidDataAccessApiUsageException.class
        );
        assertThatThrownBy(() -> friendshipRepository.findActiveFriendIds(
                viewerId,
                java.util.Arrays.asList(viewerId, null)
        )).isInstanceOfAny(
                NullPointerException.class,
                InvalidDataAccessApiUsageException.class
        );
        assertThatThrownBy(() -> friendshipRepository.findActiveFriendIds(
                viewerId,
                java.util.stream.IntStream.range(0, 51)
                        .mapToObj(ignored -> UUID.randomUUID())
                        .toList()
        )).isInstanceOfAny(
                IllegalArgumentException.class,
                InvalidDataAccessApiUsageException.class
        );
    }

    private UUID createUser() {
        return createUser(UUID.randomUUID());
    }

    private UUID createUser(UUID userId) {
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

    private void createProfile(UUID userId, String username) {
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username)
                VALUES (:userId, :username)
                """)
                .param("userId", userId)
                .param("username", username)
                .update();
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

    private Friendship newFriendship(
            UUID firstUserId,
            UUID secondUserId
    ) {
        return Friendship.create(
                UUID.randomUUID(),
                firstUserId,
                secondUserId,
                CREATED_AT
        );
    }

    private Friendship persistFriendship(Friendship friendship) {
        inTransaction(() -> {
            friendshipRepository.persist(friendship);
            friendshipRepository.flush();
        });
        return friendship;
    }

    private Throwable persistFailure(Friendship friendship) {
        return catchThrowable(() -> inTransaction(() -> {
            friendshipRepository.persist(friendship);
            friendshipRepository.flush();
        }));
    }

    private Slice<Friendship> activePage(
            UUID userId,
            int page,
            int pageSize
    ) {
        return inTransaction(() -> friendshipRepository.findActiveForUser(
                userId,
                PageRequest.of(page, pageSize)
        ));
    }

    private Slice<UUID> activeFriendIdPage(
            UUID ownerId,
            int page,
            int pageSize
    ) {
        return inTransaction(() -> friendshipRepository
                .findActiveFriendUserIdsWithProfile(
                        ownerId,
                        PageRequest.of(page, pageSize)
                ));
    }

    private Slice<UUID> visibleFriendIdPage(
            UUID ownerId,
            UUID viewerId,
            int page,
            int pageSize
    ) {
        return inTransaction(() -> friendshipRepository
                .findVisibleActiveFriendUserIds(
                        ownerId,
                        viewerId,
                        PageRequest.of(page, pageSize)
                ));
    }

    private void assertSlice(
            Slice<Friendship> slice,
            List<UUID> expectedIds,
            boolean hasNext
    ) {
        assertThat(slice.getContent())
                .extracting(Friendship::getId)
                .containsExactlyElementsOf(expectedIds);
        assertThat(slice.hasNext()).isEqualTo(hasNext);
    }

    private void assertInvalidPagination(
            UUID userId,
            Pageable pageable
    ) {
        assertThatThrownBy(() -> friendshipRepository.findActiveForUser(
                userId,
                pageable
        )).isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    private void assertInvalidFriendIdPagination(
            UUID ownerId,
            Pageable pageable
    ) {
        assertThatThrownBy(() -> friendshipRepository
                .findActiveFriendUserIdsWithProfile(ownerId, pageable))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    private void assertInvalidVisiblePagination(
            UUID ownerId,
            UUID viewerId,
            Pageable pageable
    ) {
        assertThatThrownBy(() -> friendshipRepository
                .findVisibleActiveFriendUserIds(
                        ownerId,
                        viewerId,
                        pageable
                ))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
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

    private UUID uuid(long value) {
        return new UUID(0, value);
    }

    private <T> T inTransaction(Supplier<T> operation) {
        return transactionTemplate.execute(status -> operation.get());
    }

    private void inTransaction(Runnable operation) {
        transactionTemplate.executeWithoutResult(status -> operation.run());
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
}
