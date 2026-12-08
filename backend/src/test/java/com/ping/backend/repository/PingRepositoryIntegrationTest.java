package com.ping.backend.repository;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingParticipant;
import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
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

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class PingRepositoryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant BASE_TIME =
            Instant.parse("2026-06-01T12:00:00.123456Z");

    private static final Instant NOW = BASE_TIME.plus(Duration.ofMinutes(20));

    private static final Instant EXPIRES_AT = BASE_TIME.plus(Duration.ofHours(2));

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PingRepository pingRepository;

    @Autowired
    private PingRecipientRepository recipientRepository;

    @Autowired
    private PingParticipantRepository participantRepository;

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
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void persistHeaderAndManagedMutation_avoidStaleL1AndVerifyScalarStatistics() {
        UUID creator = createEligibleUser("creator");
        UUID pingId = UUID.randomUUID();
        Ping created = Ping.create(
                pingId,
                creator,
                "Espresso Run",
                PingCategory.COFFEE,
                "Old Cafe",
                "Bring laptop",
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                5,
                BASE_TIME
        );

        inTransactionVoid(() -> {
            pingRepository.persist(created);
            pingRepository.flush();
        });

        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        Optional<PingHeader> header = inTransaction(() -> {
            Optional<PingHeader> loaded = pingRepository.findScalarHeaderById(pingId);
            assertThat(entityManager.contains(created)).isFalse();
            return loaded;
        });

        assertThat(header).contains(new PingHeader(
                pingId,
                creator,
                PingAudienceType.ALL_FRIENDS,
                PingStatus.ACTIVE,
                EXPIRES_AT,
                5
        ));
        assertThat(statistics.getEntityLoadCount()).isZero();
        assertThat(pingRepository.findScalarHeaderById(UUID.randomUUID())).isEmpty();

        assertThatThrownBy(() -> pingRepository.findByIdForUpdate(pingId))
                .isInstanceOf(IllegalTransactionStateException.class);

        Instant editTime = BASE_TIME.plus(Duration.ofMinutes(5));
        inTransactionVoid(() -> {
            PingHeader preLockHeader = pingRepository.findScalarHeaderById(pingId).orElseThrow();
            assertThat(preLockHeader.status()).isEqualTo(PingStatus.ACTIVE);

            Ping locked = pingRepository.findByIdForUpdate(pingId).orElseThrow();
            assertThat(locked.editDetails("New Roastery", "Table 4", editTime)).isTrue();
            pingRepository.flush();
        });

        PingHeader afterEdit = pingRepository.findScalarHeaderById(pingId).orElseThrow();
        assertThat(afterEdit.status()).isEqualTo(PingStatus.ACTIVE);

        Optional<PingDetailCandidate> detail = pingRepository.findAuthorizedDetail(
                pingId,
                creator,
                editTime.plusSeconds(10)
        );
        assertThat(detail).isPresent();
        assertThat(detail.get().locationText()).isEqualTo("New Roastery");
        assertThat(detail.get().note()).isEqualTo("Table 4");
        assertThat(detail.get().updatedAt()).isEqualTo(editTime);
    }

    @Test
    void findByIdForUpdate_freshnessContract_loadsLatestWithCleanL1AndKeepsAlreadyLoadedEntity() {
        UUID creator = createEligibleUser("fresh_creator");
        UUID pingId = UUID.randomUUID();
        insertPingRow(
                pingId,
                creator,
                "Freshness Ping",
                "COFFEE",
                "Initial Loc",
                PingAudienceType.ALL_FRIENDS,
                BASE_TIME,
                EXPIRES_AT,
                "ACTIVE",
                null
        );

        Ping cleanLoad = inTransaction(() -> {
            assertThat(pingRepository.findScalarHeaderById(pingId)).isPresent();
            newTx(() -> {
                Ping concurrent = pingRepository.findByIdForUpdate(pingId).orElseThrow();
                concurrent.editDetails("Updated Externally", null, NOW);
                pingRepository.flush();
            });
            return pingRepository.findByIdForUpdate(pingId).orElseThrow();
        });
        assertThat(cleanLoad.getLocationText()).isEqualTo("Updated Externally");

        Ping preloadedStale = inTransaction(() -> {
            Ping alreadyManaged = entityManager.find(Ping.class, pingId);
            assertThat(alreadyManaged.getLocationText()).isEqualTo("Updated Externally");
            newTx(() -> {
                Ping concurrent = pingRepository.findByIdForUpdate(pingId).orElseThrow();
                concurrent.editDetails("Second Update", null, NOW.plusSeconds(10));
                pingRepository.flush();
            });
            return pingRepository.findByIdForUpdate(pingId).orElseThrow();
        });
        assertThat(preloadedStale.getLocationText()).isEqualTo("Updated Externally");
    }

    @Test
    void activeFeed_enforcesFullAuthorizationLifecycleOrderingAndPrePaginationSlicing() {
        UUID viewer = createEligibleUser("viewer");
        UUID friendAll = createEligibleUser("friend_all");
        UUID friendNew = createEligibleUser("friend_new");
        UUID friendSelected = createEligibleUser("friend_selected");
        UUID friendEnded = createEligibleUser("friend_ended");
        UUID friendReAll = createEligibleUser("friend_reall");
        UUID friendReSelected = createEligibleUser("friend_reselected");
        UUID friendBlockedByViewer = createEligibleUser("blocked_by_viewer");
        UUID friendBlockedViewer = createEligibleUser("blocked_viewer");
        UUID friendUnverified = createUnverifiedOnboardedUser("unverified_host");
        UUID friendNoProfile = createVerifiedWithoutProfileUser();
        UUID stranger = createEligibleUser("stranger");

        UUID fViewerAll = insertActiveFriendship(viewer, friendAll, BASE_TIME.minusSeconds(100));
        insertActiveFriendship(viewer, friendNew, NOW.minusSeconds(5));
        UUID fViewerSelected = insertActiveFriendship(viewer, friendSelected, BASE_TIME.minusSeconds(100));
        UUID fEndedOld = insertEndedFriendship(viewer, friendEnded, BASE_TIME.minusSeconds(100), BASE_TIME.plusSeconds(5));
        insertEndedFriendship(viewer, friendReAll, BASE_TIME.minusSeconds(100), BASE_TIME.plusSeconds(5));
        insertActiveFriendship(viewer, friendReAll, BASE_TIME.plusSeconds(20));
        UUID fReSelOld = insertEndedFriendship(viewer, friendReSelected, BASE_TIME.minusSeconds(100), BASE_TIME.plusSeconds(5));
        insertActiveFriendship(viewer, friendReSelected, BASE_TIME.plusSeconds(20));
        insertEndedFriendship(viewer, friendBlockedByViewer, BASE_TIME.minusSeconds(100), BASE_TIME.plusSeconds(5));
        insertBlock(viewer, friendBlockedByViewer);
        insertEndedFriendship(viewer, friendBlockedViewer, BASE_TIME.minusSeconds(100), BASE_TIME.plusSeconds(5));
        insertBlock(friendBlockedViewer, viewer);
        insertActiveFriendship(viewer, friendUnverified, BASE_TIME.minusSeconds(100));
        insertActiveFriendship(viewer, friendNoProfile, BASE_TIME.minusSeconds(100));

        UUID visible1Own = UUID.fromString("00000000-0000-0000-0000-0000000000a1");
        UUID visible2FriendAll = UUID.fromString("00000000-0000-0000-0000-0000000000a2");
        UUID visible3NewFriend = UUID.randomUUID();
        UUID visible4Selected = UUID.randomUUID();
        UUID visible5ReFriendedAll = UUID.randomUUID();
        UUID visibleBoundaryPlus1us = UUID.randomUUID();

        Instant newestTs = BASE_TIME;
        insertPingRow(visible2FriendAll, friendAll, "Visible 2", "COFFEE", null, PingAudienceType.ALL_FRIENDS, newestTs, EXPIRES_AT, "ACTIVE", null);
        insertPingRow(visible1Own, viewer, "Visible 1", "COFFEE", null, PingAudienceType.ALL_FRIENDS, newestTs, EXPIRES_AT, "ACTIVE", null);
        insertPingRow(visible3NewFriend, friendNew, "Visible New Friend", "STUDY", null, PingAudienceType.ALL_FRIENDS, newestTs.minusSeconds(1), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(visible4Selected, friendSelected, "Visible Selected", "MOVIES", null, PingAudienceType.SELECTED_FRIENDS, newestTs.minusSeconds(2), EXPIRES_AT, "ACTIVE", null);
        insertRecipientRow(visible4Selected, viewer, fViewerSelected);
        insertPingRow(visible5ReFriendedAll, friendReAll, "Visible ReFriended ALL", "FOOD", null, PingAudienceType.ALL_FRIENDS, newestTs.minusSeconds(3), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(visibleBoundaryPlus1us, friendAll, "Expires +1us", "OTHER", null, PingAudienceType.ALL_FRIENDS, newestTs.minusSeconds(4), NOW.plusNanos(1000), "ACTIVE", null);

        Instant futureSkew = NOW.plusSeconds(5);
        UUID inacc1FutureCreated = UUID.randomUUID();
        UUID inacc2Unselected = UUID.randomUUID();
        UUID inacc3Stranger = UUID.randomUUID();
        UUID inacc4EndedFriend = UUID.randomUUID();
        UUID inacc5ReSel = UUID.randomUUID();
        UUID inacc6Blocked1 = UUID.randomUUID();
        UUID inacc7Blocked2 = UUID.randomUUID();
        UUID inacc8HostUnverified = UUID.randomUUID();
        UUID inacc9HostNoProfile = UUID.randomUUID();
        UUID inacc10Cancelled = UUID.randomUUID();
        UUID inacc11ExactExpiry = UUID.randomUUID();
        UUID inacc12WrongPairRecipient = UUID.randomUUID();

        insertPingRow(inacc1FutureCreated, friendAll, "Future Created", "OTHER", null, PingAudienceType.ALL_FRIENDS, NOW.plusSeconds(1), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc2Unselected, friendSelected, "Not Invited", "OTHER", null, PingAudienceType.SELECTED_FRIENDS, newestTs.plusMillis(10), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc3Stranger, stranger, "Stranger Ping", "OTHER", null, PingAudienceType.ALL_FRIENDS, newestTs.plusMillis(11), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc4EndedFriend, friendEnded, "Ended Friendship", "OTHER", null, PingAudienceType.ALL_FRIENDS, newestTs.plusMillis(12), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc5ReSel, friendReSelected, "Ended Selected Not Restored", "OTHER", null, PingAudienceType.SELECTED_FRIENDS, newestTs.plusMillis(13), EXPIRES_AT, "ACTIVE", null);
        insertRecipientRow(inacc5ReSel, viewer, fReSelOld);
        insertPingRow(inacc6Blocked1, friendBlockedByViewer, "Blocked 1", "OTHER", null, PingAudienceType.ALL_FRIENDS, newestTs.plusMillis(14), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc7Blocked2, friendBlockedViewer, "Blocked 2", "OTHER", null, PingAudienceType.ALL_FRIENDS, newestTs.plusMillis(15), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc8HostUnverified, friendUnverified, "Host Unverified", "OTHER", null, PingAudienceType.ALL_FRIENDS, newestTs.plusMillis(16), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc9HostNoProfile, friendNoProfile, "Host No Profile", "OTHER", null, PingAudienceType.ALL_FRIENDS, newestTs.plusMillis(17), EXPIRES_AT, "ACTIVE", null);
        insertPingRow(inacc10Cancelled, friendAll, "Cancelled", "OTHER", null, PingAudienceType.ALL_FRIENDS, BASE_TIME, EXPIRES_AT, "CANCELLED", BASE_TIME.plusSeconds(1));
        insertPingRow(inacc11ExactExpiry, friendAll, "Exact Expiry", "OTHER", null, PingAudienceType.ALL_FRIENDS, BASE_TIME, NOW, "ACTIVE", null);
        insertPingRow(inacc12WrongPairRecipient, friendAll, "Wrong Pair Selected", "OTHER", null, PingAudienceType.SELECTED_FRIENDS, newestTs.minusSeconds(5), EXPIRES_AT, "ACTIVE", null);
        insertRecipientRow(inacc12WrongPairRecipient, viewer, fViewerSelected);

        Slice<PingFeedCandidate> page0 = pingRepository.findAuthorizedActiveFeed(viewer, NOW, PageRequest.of(0, 4));
        Slice<PingFeedCandidate> page1 = pingRepository.findAuthorizedActiveFeed(viewer, NOW, PageRequest.of(1, 4));

        assertThat(page0.hasNext()).isTrue();
        assertThat(page1.hasNext()).isFalse();
        assertThat(page0.getContent()).extracting(PingFeedCandidate::pingId).containsExactly(
                visible1Own,
                visible2FriendAll,
                visible3NewFriend,
                visible4Selected
        );
        assertThat(page1.getContent()).extracting(PingFeedCandidate::pingId).containsExactly(
                visible5ReFriendedAll,
                visibleBoundaryPlus1us
        );

        assertThat(fViewerAll).isNotNull();
        assertThat(fEndedOld).isNotNull();
        assertThat(futureSkew).isAfter(NOW);
    }

    @Test
    void detail_enforcesActiveVsTerminalAndHostAndWrongPairRules() {
        UUID host = createEligibleUser("detail_host");
        UUID joinedFriend = createEligibleUser("detail_joined");
        UUID leftFriend = createEligibleUser("detail_left");
        UUID unjoinedFriend = createEligibleUser("detail_unjoined");

        UUID fJoined = insertActiveFriendship(host, joinedFriend, BASE_TIME.minusSeconds(50));
        UUID fLeft = insertActiveFriendship(host, leftFriend, BASE_TIME.minusSeconds(50));
        UUID fUnjoined = insertActiveFriendship(host, unjoinedFriend, BASE_TIME.minusSeconds(50));
        UUID fWrongPair = insertActiveFriendship(joinedFriend, leftFriend, BASE_TIME.minusSeconds(50));

        UUID activeSelectedId = UUID.randomUUID();
        UUID cancelledAllId = UUID.randomUUID();
        UUID expiredAllId = UUID.randomUUID();
        UUID terminalSelectedEndedInviteId = UUID.randomUUID();

        insertPingRow(activeSelectedId, host, "Active Selected", "FOOD", null, PingAudienceType.SELECTED_FRIENDS, BASE_TIME, EXPIRES_AT, "ACTIVE", null);
        insertRecipientRow(activeSelectedId, joinedFriend, fJoined);

        insertPingRow(cancelledAllId, host, "Cancelled All", "FOOD", null, PingAudienceType.ALL_FRIENDS, BASE_TIME, EXPIRES_AT, "CANCELLED", BASE_TIME.plusSeconds(30));
        insertJoinedRow(cancelledAllId, joinedFriend, fJoined, BASE_TIME.plusSeconds(10));
        insertLeftRow(cancelledAllId, leftFriend, fLeft, BASE_TIME.plusSeconds(10), BASE_TIME.plusSeconds(20));

        insertPingRow(expiredAllId, host, "Expired All", "COFFEE", null, PingAudienceType.ALL_FRIENDS, BASE_TIME, NOW, "ACTIVE", null);
        insertJoinedRow(expiredAllId, joinedFriend, fJoined, BASE_TIME.plusSeconds(10));

        insertPingRow(terminalSelectedEndedInviteId, host, "Terminal Selected", "SPORTS", null, PingAudienceType.SELECTED_FRIENDS, BASE_TIME, EXPIRES_AT, "CANCELLED", BASE_TIME.plusSeconds(30));
        insertRecipientRow(terminalSelectedEndedInviteId, joinedFriend, fWrongPair);
        insertJoinedRow(terminalSelectedEndedInviteId, joinedFriend, fJoined, BASE_TIME.plusSeconds(10));

        assertThat(pingRepository.findAuthorizedDetail(activeSelectedId, host, NOW)).isPresent();
        assertThat(pingRepository.findAuthorizedDetail(activeSelectedId, joinedFriend, NOW)).isPresent();
        assertThat(pingRepository.findAuthorizedDetail(activeSelectedId, unjoinedFriend, NOW)).isEmpty();
        assertThat(pingRepository.findAuthorizedDetail(UUID.randomUUID(), host, NOW)).isEmpty();

        assertThat(pingRepository.findAuthorizedDetail(cancelledAllId, host, EXPIRES_AT.plusSeconds(10)))
                .get()
                .extracting(PingDetailCandidate::status)
                .isEqualTo(PingStatus.CANCELLED);
        assertThat(pingRepository.findAuthorizedDetail(cancelledAllId, joinedFriend, EXPIRES_AT.plusSeconds(10)))
                .isPresent();
        assertThat(pingRepository.findAuthorizedDetail(cancelledAllId, leftFriend, NOW)).isEmpty();
        assertThat(pingRepository.findAuthorizedDetail(cancelledAllId, unjoinedFriend, NOW)).isEmpty();

        assertThat(pingRepository.findAuthorizedDetail(expiredAllId, joinedFriend, NOW)).isPresent();
        assertThat(pingRepository.findAuthorizedDetail(expiredAllId, unjoinedFriend, NOW)).isEmpty();

        assertThat(pingRepository.findAuthorizedDetail(terminalSelectedEndedInviteId, joinedFriend, NOW))
                .isEmpty();

        UUID wrongPairJoinPing = UUID.randomUUID();
        insertPingRow(wrongPairJoinPing, host, "Wrong Pair Participant", "OTHER", null, PingAudienceType.ALL_FRIENDS, BASE_TIME, EXPIRES_AT, "CANCELLED", BASE_TIME.plusSeconds(10));
        insertJoinedRow(wrongPairJoinPing, leftFriend, fWrongPair, BASE_TIME.plusSeconds(5));
        assertThat(pingRepository.findAuthorizedDetail(wrongPairJoinPing, leftFriend, NOW)).isEmpty();

        UUID reFriendedFriend = createEligibleUser("detail_refriend");
        UUID selectedReFriendId = UUID.randomUUID();
        UUID fOldInv = insertEndedFriendship(host, reFriendedFriend, BASE_TIME.minusSeconds(100), BASE_TIME.plusSeconds(2));
        UUID fNewActive = insertActiveFriendship(host, reFriendedFriend, BASE_TIME.plusSeconds(5));
        insertPingRow(selectedReFriendId, host, "Ended Invite ReFriend", "OTHER", null, PingAudienceType.SELECTED_FRIENDS, BASE_TIME, EXPIRES_AT, "CANCELLED", BASE_TIME.plusSeconds(10));
        insertRecipientRow(selectedReFriendId, reFriendedFriend, fOldInv);
        insertJoinedRow(selectedReFriendId, reFriendedFriend, fNewActive, BASE_TIME.plusSeconds(8));
        assertThat(pingRepository.findAuthorizedDetail(selectedReFriendId, reFriendedFriend, NOW)).isEmpty();

        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", host)
                .update();
        assertThat(pingRepository.findAuthorizedDetail(activeSelectedId, joinedFriend, NOW)).isEmpty();
        assertThat(pingRepository.findAuthorizedDetail(activeSelectedId, host, NOW)).isEmpty();

        jdbcClient.sql("UPDATE users SET email_verified_at = :ts WHERE id = :id")
                .param("ts", OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC))
                .param("id", host)
                .update();
        insertBlock(host, joinedFriend);
        assertThat(pingRepository.findAuthorizedDetail(cancelledAllId, joinedFriend, NOW)).isEmpty();
    }

    @Test
    void backwardClock_futureCreatedPingExcludedFromFeedAndNonHostDetailWhileCreatorDetailRemainsReadable() {
        UUID creator = createEligibleUser("clock_host");
        UUID friend = createEligibleUser("clock_friend");
        insertActiveFriendship(creator, friend, BASE_TIME.minusSeconds(50));

        UUID futurePingId = UUID.randomUUID();
        Instant createdInFuture = NOW.plusSeconds(30);
        Instant expiresLater = createdInFuture.plus(Duration.ofHours(2));
        insertPingRow(
                futurePingId,
                creator,
                "Future Created Ping",
                "COFFEE",
                null,
                PingAudienceType.ALL_FRIENDS,
                createdInFuture,
                expiresLater,
                "ACTIVE",
                null
        );

        assertThat(pingRepository.findAuthorizedActiveFeed(friend, NOW, PageRequest.of(0, 20))
                .getContent()).isEmpty();
        assertThat(pingRepository.findAuthorizedActiveFeed(creator, NOW, PageRequest.of(0, 20))
                .getContent()).isEmpty();
        assertThat(pingRepository.findAuthorizedDetail(futurePingId, friend, NOW)).isEmpty();
        assertThat(pingRepository.findAuthorizedDetail(futurePingId, creator, NOW)).isPresent();

        inTransactionVoid(() -> {
            Ping locked = pingRepository.findByIdForUpdate(futurePingId).orElseThrow();
            assertThat(locked.isEffectivelyActive(NOW)).isFalse();
            assertThatThrownBy(() -> locked.editDetails("Blocked", null, NOW))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> locked.cancel(NOW))
                    .isInstanceOf(IllegalArgumentException.class);
        });
    }

    private UUID createEligibleUser(String prefix) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC);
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
                INSERT INTO user_profiles
                    (user_id, username, created_at, updated_at)
                VALUES
                    (:id, :username, :ts, :ts)
                """)
                .param("id", id)
                .param("username", "u." + id.toString().substring(0, 8))
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private UUID createUnverifiedOnboardedUser(String prefix) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', :name, :ts, :ts, NULL)
                """)
                .param("id", id)
                .param("email", prefix + "-" + id + "@example.com")
                .param("name", prefix)
                .param("ts", ts)
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles
                    (user_id, username, created_at, updated_at)
                VALUES
                    (:id, :username, :ts, :ts)
                """)
                .param("id", id)
                .param("username", "unv." + id.toString().substring(0, 8))
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private UUID createVerifiedWithoutProfileUser() {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', 'NoProfile', :ts, :ts, :ts)
                """)
                .param("id", id)
                .param("email", "noprof-" + id + "@example.com")
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private UUID insertActiveFriendship(UUID first, UUID second, Instant createdAt) {
        UUID id = UUID.randomUUID();
        UUID low = compareUnsigned(first, second) < 0 ? first : second;
        UUID high = low.equals(first) ? second : first;
        OffsetDateTime ts = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO friendships (id, user_low_id, user_high_id, created_at)
                VALUES (:id, :low, :high, :ts)
                """)
                .param("id", id)
                .param("low", low)
                .param("high", high)
                .param("ts", ts)
                .update();
        return id;
    }

    private UUID insertEndedFriendship(
            UUID first,
            UUID second,
            Instant createdAt,
            Instant endedAt
    ) {
        UUID id = UUID.randomUUID();
        UUID low = compareUnsigned(first, second) < 0 ? first : second;
        UUID high = low.equals(first) ? second : first;
        jdbcClient.sql("""
                INSERT INTO friendships
                    (id, user_low_id, user_high_id, created_at, ended_at, ended_by, end_reason)
                VALUES
                    (:id, :low, :high, :createdAt, :endedAt, :endedBy, 'UNFRIENDED')
                """)
                .param("id", id)
                .param("low", low)
                .param("high", high)
                .param("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .param("endedAt", OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC))
                .param("endedBy", first)
                .update();
        return id;
    }

    private void insertBlock(UUID blocker, UUID blocked) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blocker, :blocked, :ts)
                """)
                .param("blocker", blocker)
                .param("blocked", blocked)
                .param("ts", OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC))
                .update();
    }

    private void insertPingRow(
            UUID id,
            UUID creatorId,
            String title,
            String category,
            String locationText,
            PingAudienceType audienceType,
            Instant createdAt,
            Instant expiresAt,
            String status,
            Instant cancelledAt
    ) {
        OffsetDateTime createdTs = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC);
        OffsetDateTime updatedTs = cancelledAt != null
                ? OffsetDateTime.ofInstant(cancelledAt, ZoneOffset.UTC)
                : createdTs;
        jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, location_text, audience_type,
                     expires_at, status, cancelled_at, created_at, updated_at)
                VALUES
                    (:id, :creatorId, :title, :category, :location, :audience,
                     :expiresAt, :status, :cancelledAt, :createdAt, :updatedAt)
                """)
                .param("id", id)
                .param("creatorId", creatorId)
                .param("title", title)
                .param("category", category)
                .param("location", locationText)
                .param("audience", audienceType.name())
                .param("expiresAt", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                .param("status", status)
                .param("cancelledAt", cancelledAt == null ? null : OffsetDateTime.ofInstant(cancelledAt, ZoneOffset.UTC))
                .param("createdAt", createdTs)
                .param("updatedAt", updatedTs)
                .update();
    }

    private void insertRecipientRow(UUID pingId, UUID recipientId, UUID friendshipId) {
        inTransactionVoid(() -> {
            recipientRepository.persist(
                    PingRecipient.create(pingId, recipientId, friendshipId, BASE_TIME)
            );
            recipientRepository.flush();
        });
    }

    private void insertJoinedRow(UUID pingId, UUID userId, UUID friendshipId, Instant joinedAt) {
        inTransactionVoid(() -> {
            participantRepository.persist(PingParticipant.join(
                    UUID.randomUUID(),
                    pingId,
                    userId,
                    friendshipId,
                    joinedAt
            ));
            participantRepository.flush();
        });
    }

    private void insertLeftRow(
            UUID pingId,
            UUID userId,
            UUID friendshipId,
            Instant joinedAt,
            Instant leftAt
    ) {
        inTransactionVoid(() -> {
            PingParticipant p = PingParticipant.join(
                    UUID.randomUUID(),
                    pingId,
                    userId,
                    friendshipId,
                    joinedAt
            );
            p.leave(leftAt);
            participantRepository.persist(p);
            participantRepository.flush();
        });
    }

    private static int compareUnsigned(UUID first, UUID second) {
        int msb = Long.compareUnsigned(first.getMostSignificantBits(), second.getMostSignificantBits());
        return msb != 0 ? msb : Long.compareUnsigned(first.getLeastSignificantBits(), second.getLeastSignificantBits());
    }

    private <T> T inTransaction(Supplier<T> supplier) {
        return transactionTemplate.execute(status -> supplier.get());
    }

    private void inTransactionVoid(Runnable runnable) {
        transactionTemplate.executeWithoutResult(status -> runnable.run());
    }

    private void newTx(Runnable runnable) {
        TransactionTemplate fresh = new TransactionTemplate(transactionManager);
        fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        fresh.executeWithoutResult(status -> runnable.run());
    }
}
