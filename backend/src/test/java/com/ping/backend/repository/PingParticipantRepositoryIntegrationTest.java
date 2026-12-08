package com.ping.backend.repository;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingParticipant;
import com.ping.backend.entity.PingParticipantStatus;
import com.ping.backend.entity.UserPair;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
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
class PingParticipantRepositoryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant BASE_TIME =
            Instant.parse("2026-06-01T12:00:00.123456Z");

    private static final Instant EXPIRES_AT =
            BASE_TIME.plus(Duration.ofHours(3));

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PingRepository pingRepository;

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
    void authoritativeFriendSeatCount_respectsGenerationWrongPairBlocksAndTemporaryEligibilityLoss() {
        UUID creator = createEligibleUser("seat_host");
        UUID valid1 = createEligibleUser("valid1");
        UUID valid2 = createEligibleUser("valid2");
        UUID leftUser = createEligibleUser("left_user");
        UUID reFriendedOldSeat = createEligibleUser("refriend");
        UUID blockedCreator = createEligibleUser("blocked_c");
        UUID unverifiedParticipant = createEligibleUser("temp_unv");
        UUID lostProfileParticipant = createEligibleUser("temp_noprof");
        UUID wrongPairUser = createEligibleUser("wrong_pair");

        UUID f1 = insertFriendship(creator, valid1, BASE_TIME.minusSeconds(100), null);
        UUID f2 = insertFriendship(creator, valid2, BASE_TIME.minusSeconds(100), null);
        UUID fLeft = insertFriendship(creator, leftUser, BASE_TIME.minusSeconds(100), null);
        UUID fOldEnded = insertFriendship(creator, reFriendedOldSeat, BASE_TIME.minusSeconds(100), BASE_TIME.minusSeconds(10));
        UUID fNewActive = insertFriendship(creator, reFriendedOldSeat, BASE_TIME.minusSeconds(5), null);
        UUID fBlocked = insertFriendship(creator, blockedCreator, BASE_TIME.minusSeconds(100), null);
        UUID fTempUnv = insertFriendship(creator, unverifiedParticipant, BASE_TIME.minusSeconds(100), null);
        UUID fTempNoProf = insertFriendship(creator, lostProfileParticipant, BASE_TIME.minusSeconds(100), null);
        UUID fWrongPair = insertFriendship(valid1, wrongPairUser, BASE_TIME.minusSeconds(100), null);

        UUID emptyPingId = UUID.randomUUID();
        UUID pingId = UUID.randomUUID();

        inTransactionVoid(() -> {
            pingRepository.persist(Ping.create(
                    emptyPingId, creator, "Empty", PingCategory.OTHER, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, 5, BASE_TIME
            ));
            pingRepository.persist(Ping.create(
                    pingId, creator, "Seat Matrix", PingCategory.GAMING, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, 10, BASE_TIME
            ));
            pingRepository.flush();
        });

        assertThat(participantRepository.countAuthoritativeOccupiedFriendSeats(emptyPingId)).isZero();

        UUID reFriendedRowId = UUID.randomUUID();
        inTransactionVoid(() -> {
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, valid1, f1, BASE_TIME.plusSeconds(1)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, valid2, f2, BASE_TIME.plusSeconds(2)));
            PingParticipant leftP = PingParticipant.join(UUID.randomUUID(), pingId, leftUser, fLeft, BASE_TIME.plusSeconds(3));
            leftP.leave(BASE_TIME.plusSeconds(4));
            participantRepository.persist(leftP);
            participantRepository.persist(PingParticipant.join(reFriendedRowId, pingId, reFriendedOldSeat, fOldEnded, BASE_TIME.plusSeconds(5)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, blockedCreator, fBlocked, BASE_TIME.plusSeconds(6)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, unverifiedParticipant, fTempUnv, BASE_TIME.plusSeconds(7)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, lostProfileParticipant, fTempNoProf, BASE_TIME.plusSeconds(8)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, wrongPairUser, fWrongPair, BASE_TIME.plusSeconds(9)));
            participantRepository.flush();
        });

        insertBlock(creator, blockedCreator);
        insertBlock(valid1, valid2);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", unverifiedParticipant).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", lostProfileParticipant).update();

        assertThat(participantRepository.countAuthoritativeOccupiedFriendSeats(pingId)).isEqualTo(4L);

        assertThat(participantRepository.existsValidJoinedParticipation(pingId, valid1)).isTrue();
        assertThat(participantRepository.existsValidJoinedParticipation(pingId, unverifiedParticipant)).isTrue();
        assertThat(participantRepository.existsValidParticipationForProtectiveLeave(pingId, unverifiedParticipant)).isTrue();
        assertThat(participantRepository.existsValidParticipationForProtectiveLeave(pingId, leftUser)).isTrue();
        assertThat(participantRepository.existsValidJoinedParticipation(pingId, leftUser)).isFalse();
        assertThat(participantRepository.existsValidJoinedParticipation(pingId, reFriendedOldSeat)).isFalse();
        assertThat(participantRepository.existsValidParticipationForProtectiveLeave(pingId, reFriendedOldSeat)).isFalse();
        assertThat(participantRepository.existsValidParticipationForProtectiveLeave(pingId, blockedCreator)).isFalse();
        assertThat(participantRepository.existsValidJoinedParticipation(pingId, wrongPairUser)).isFalse();

        Optional<PingParticipantState> rawRevoked = participantRepository.findRawParticipationState(pingId, reFriendedOldSeat);
        assertThat(rawRevoked).contains(new PingParticipantState(reFriendedRowId, fOldEnded, PingParticipantStatus.JOINED));

        inTransactionVoid(() -> {
            PingParticipant managed = participantRepository
                    .findManagedByPingIdAndUserId(pingId, reFriendedOldSeat)
                    .orElseThrow();
            managed.rejoin(fNewActive, BASE_TIME.plusSeconds(30));
            participantRepository.flush();
        });

        assertThat(participantRepository.countAuthoritativeOccupiedFriendSeats(pingId)).isEqualTo(5L);
        assertThat(participantRepository.existsValidJoinedParticipation(pingId, reFriendedOldSeat)).isTrue();
    }

    @Test
    void visibleJoinersAndCount_enforceJoinersOnlyPrivacyFilteringOrderingAndReconciliation() {
        UUID creator = createEligibleUser("vis_host");
        UUID viewer = createEligibleUser("vis_viewer");
        UUID j1HiddenByViewerBlock = createEligibleUser("j1_vblock");
        UUID j2Visible = createEligibleUser("j2_vis");
        UUID j3Unverified = createEligibleUser("j3_unv");
        UUID j4VisibleSameTsLow = createEligibleUser("j4_same");
        UUID j5NoProfile = createEligibleUser("j5_noprof");
        UUID j6Ended = createEligibleUser("j6_ended");
        UUID j7Left = createEligibleUser("j7_left");
        UUID j8WrongPair = createEligibleUser("j8_wrong");
        UUID j9CreatorBlock = createEligibleUser("j9_cblock");

        UUID fViewer = insertFriendship(creator, viewer, BASE_TIME.minusSeconds(100), null);
        UUID f1 = insertFriendship(creator, j1HiddenByViewerBlock, BASE_TIME.minusSeconds(100), null);
        UUID f2 = insertFriendship(creator, j2Visible, BASE_TIME.minusSeconds(100), null);
        UUID f3 = insertFriendship(creator, j3Unverified, BASE_TIME.minusSeconds(100), null);
        UUID f4 = insertFriendship(creator, j4VisibleSameTsLow, BASE_TIME.minusSeconds(100), null);
        UUID f5 = insertFriendship(creator, j5NoProfile, BASE_TIME.minusSeconds(100), null);
        UUID f6 = insertFriendship(creator, j6Ended, BASE_TIME.minusSeconds(100), BASE_TIME.minusSeconds(10));
        UUID f7 = insertFriendship(creator, j7Left, BASE_TIME.minusSeconds(100), null);
        UUID f8 = insertFriendship(j2Visible, j8WrongPair, BASE_TIME.minusSeconds(100), null);
        UUID f9 = insertFriendship(creator, j9CreatorBlock, BASE_TIME.minusSeconds(100), null);

        UUID pingId = UUID.randomUUID();
        Instant t1 = BASE_TIME.plusSeconds(10);
        Instant tShared = BASE_TIME.plusSeconds(20);
        Instant tLast = BASE_TIME.plusSeconds(30);

        UUID visibleOrderedMiddle = compareUnsigned(viewer, j4VisibleSameTsLow) < 0 ? viewer : j4VisibleSameTsLow;
        UUID visibleOrderedLast = visibleOrderedMiddle.equals(viewer) ? j4VisibleSameTsLow : viewer;

        inTransactionVoid(() -> {
            pingRepository.persist(Ping.create(
                    pingId, creator, "Visibility Ping", PingCategory.HANGOUT, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, null, BASE_TIME
            ));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j1HiddenByViewerBlock, f1, BASE_TIME.plusSeconds(5)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j2Visible, f2, t1));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j3Unverified, f3, t1.plusSeconds(1)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j4VisibleSameTsLow, f4, tShared));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, viewer, fViewer, tShared));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j5NoProfile, f5, tLast));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j6Ended, f6, tLast));
            PingParticipant leftP = PingParticipant.join(UUID.randomUUID(), pingId, j7Left, f7, tLast);
            leftP.leave(tLast.plusSeconds(1));
            participantRepository.persist(leftP);
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j8WrongPair, f8, tLast));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingId, j9CreatorBlock, f9, tLast));
            participantRepository.flush();
        });

        insertBlock(viewer, j1HiddenByViewerBlock);
        insertBlock(j9CreatorBlock, creator);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", j3Unverified).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", j5NoProfile).update();

        assertThat(participantRepository.countAuthoritativeOccupiedFriendSeats(pingId)).isEqualTo(6L);

        long visibleJoiners = participantRepository.countVisibleJoiners(pingId, viewer);
        assertThat(visibleJoiners).isEqualTo(3L);

        Slice<UUID> page0 = participantRepository.findVisibleJoinerUserIds(pingId, viewer, PageRequest.of(0, 2));
        Slice<UUID> page1 = participantRepository.findVisibleJoinerUserIds(pingId, viewer, PageRequest.of(1, 2));

        assertThat(page0.hasNext()).isTrue();
        assertThat(page1.hasNext()).isFalse();

        List<UUID> allVisible = new ArrayList<>();
        allVisible.addAll(page0.getContent());
        allVisible.addAll(page1.getContent());

        assertThat(allVisible).containsExactly(j2Visible, visibleOrderedMiddle, visibleOrderedLast);
        assertThat(allVisible).doesNotContain(creator);
        assertThat(allVisible.size()).isEqualTo((int) visibleJoiners);
    }

    @Test
    void findParticipationSummaries_enforcesBoundsMatchesSinglePingCountsAndAvoidsEntityLoads() {
        UUID hostViewer = createEligibleUser("batch_host_viewer");
        UUID otherHost = createEligibleUser("batch_other_host");
        UUID blockedByViewer = createEligibleUser("batch_bv");
        UUID unverified = createEligibleUser("batch_unv");
        UUID noProfile = createEligibleUser("batch_noprof");
        UUID creatorBlocked = createEligibleUser("batch_cb");
        UUID wrongPairFriend = createEligibleUser("batch_wrong");
        UUID reFriendedFriend = createEligibleUser("batch_refriend");
        UUID regularJoiner = createEligibleUser("batch_reg");

        UUID fHostWithViewer = insertFriendship(otherHost, hostViewer, BASE_TIME.minusSeconds(100), null);
        UUID fOtherBlockedByViewer = insertFriendship(otherHost, blockedByViewer, BASE_TIME.minusSeconds(100), null);
        UUID fOtherUnverified = insertFriendship(otherHost, unverified, BASE_TIME.minusSeconds(100), null);
        UUID fOtherNoProfile = insertFriendship(otherHost, noProfile, BASE_TIME.minusSeconds(100), null);
        UUID fOtherCreatorBlocked = insertFriendship(otherHost, creatorBlocked, BASE_TIME.minusSeconds(100), null);
        UUID fWrongPair = insertFriendship(regularJoiner, wrongPairFriend, BASE_TIME.minusSeconds(100), null);
        UUID fOldEndedReFriend = insertFriendship(otherHost, reFriendedFriend, BASE_TIME.minusSeconds(100), BASE_TIME.minusSeconds(10));
        insertFriendship(otherHost, reFriendedFriend, BASE_TIME.minusSeconds(5), null);
        UUID fRegular = insertFriendship(otherHost, regularJoiner, BASE_TIME.minusSeconds(100), null);
        UUID revokedHost = createEligibleUser("batch_revoked_host");
        UUID fEndedHostWithViewer = insertFriendship(revokedHost, hostViewer, BASE_TIME.minusSeconds(100), BASE_TIME.minusSeconds(10));
        insertFriendship(revokedHost, hostViewer, BASE_TIME.minusSeconds(5), null);

        UUID pingZeroJoiners = UUID.randomUUID();
        UUID pingMixed = UUID.randomUUID();
        UUID pingViewerLeft = UUID.randomUUID();
        UUID pingViewerRevoked = UUID.randomUUID();
        UUID pingViewerBlockedCreator = UUID.randomUUID();
        UUID blockedCreator = createEligibleUser("batch_blocked_host");
        UUID fViewerBlockedCreator = insertFriendship(blockedCreator, hostViewer, BASE_TIME.minusSeconds(100), null);

        inTransactionVoid(() -> {
            pingRepository.persist(Ping.create(
                    pingZeroJoiners, hostViewer, "Host Zero", PingCategory.OTHER, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, null, BASE_TIME
            ));
            pingRepository.persist(Ping.create(
                    pingMixed, otherHost, "Mixed Seats", PingCategory.COFFEE, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, 10, BASE_TIME
            ));
            pingRepository.persist(Ping.create(
                    pingViewerLeft, otherHost, "Viewer Left", PingCategory.FOOD, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, null, BASE_TIME
            ));
            pingRepository.persist(Ping.create(
                    pingViewerRevoked, revokedHost, "Viewer Revoked", PingCategory.MOVIES, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, null, BASE_TIME
            ));
            pingRepository.persist(Ping.create(
                    pingViewerBlockedCreator, blockedCreator, "Creator Block", PingCategory.STUDY, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, null, BASE_TIME
            ));

            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingMixed, hostViewer, fHostWithViewer, BASE_TIME.plusSeconds(1)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingMixed, blockedByViewer, fOtherBlockedByViewer, BASE_TIME.plusSeconds(2)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingMixed, unverified, fOtherUnverified, BASE_TIME.plusSeconds(3)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingMixed, noProfile, fOtherNoProfile, BASE_TIME.plusSeconds(4)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingMixed, creatorBlocked, fOtherCreatorBlocked, BASE_TIME.plusSeconds(5)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingMixed, wrongPairFriend, fWrongPair, BASE_TIME.plusSeconds(6)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingMixed, reFriendedFriend, fOldEndedReFriend, BASE_TIME.plusSeconds(7)));
            PingParticipant leftOther = PingParticipant.join(UUID.randomUUID(), pingMixed, regularJoiner, fRegular, BASE_TIME.plusSeconds(8));
            leftOther.leave(BASE_TIME.plusSeconds(9));
            participantRepository.persist(leftOther);

            PingParticipant viewerLeftP = PingParticipant.join(UUID.randomUUID(), pingViewerLeft, hostViewer, fHostWithViewer, BASE_TIME.plusSeconds(2));
            viewerLeftP.leave(BASE_TIME.plusSeconds(4));
            participantRepository.persist(viewerLeftP);

            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingViewerRevoked, hostViewer, fEndedHostWithViewer, BASE_TIME.plusSeconds(2)));
            participantRepository.persist(PingParticipant.join(UUID.randomUUID(), pingViewerBlockedCreator, hostViewer, fViewerBlockedCreator, BASE_TIME.plusSeconds(2)));
            participantRepository.flush();
        });

        insertBlock(hostViewer, blockedByViewer);
        insertBlock(otherHost, creatorBlocked);
        insertBlock(blockedCreator, hostViewer);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", unverified).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", noProfile).update();

        assertThat(participantRepository.findParticipationSummaries(List.of(), hostViewer)).isEmpty();
        assertThatThrownBy(() -> participantRepository.findParticipationSummaries(null, hostViewer))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> participantRepository.findParticipationSummaries(List.of(pingZeroJoiners), null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> participantRepository.findParticipationSummaries(Collections.singletonList(null), hostViewer))
                .isInstanceOf(NullPointerException.class);

        List<UUID> oversizedUnique = new ArrayList<>();
        List<UUID> oversizedDuplicates = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            oversizedUnique.add(UUID.randomUUID());
            oversizedDuplicates.add(pingZeroJoiners);
        }
        assertThatThrownBy(() -> participantRepository.findParticipationSummaries(oversizedUnique, hostViewer))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 50");
        assertThatThrownBy(() -> participantRepository.findParticipationSummaries(oversizedDuplicates, hostViewer))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 50");

        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        UUID missingPingId = UUID.randomUUID();
        List<PingParticipationSummary> batch = inTransaction(() ->
                participantRepository.findParticipationSummaries(
                        List.of(
                                pingViewerBlockedCreator,
                                pingMixed,
                                missingPingId,
                                pingMixed,
                                pingZeroJoiners,
                                pingViewerLeft,
                                pingViewerRevoked
                        ),
                        hostViewer
                )
        );
        assertThat(statistics.getEntityLoadCount()).isZero();

        assertThat(batch).containsExactly(
                new PingParticipationSummary(pingViewerBlockedCreator, 0L, 0L, false),
                new PingParticipationSummary(
                        pingMixed,
                        participantRepository.countAuthoritativeOccupiedFriendSeats(pingMixed),
                        participantRepository.countVisibleJoiners(pingMixed, hostViewer),
                        participantRepository.existsValidJoinedParticipation(pingMixed, hostViewer)
                ),
                new PingParticipationSummary(pingZeroJoiners, 0L, 0L, false),
                new PingParticipationSummary(pingViewerLeft, 0L, 0L, false),
                new PingParticipationSummary(pingViewerRevoked, 0L, 0L, false)
        );

        assertThat(batch.get(1).authoritativeOccupiedFriendSeats()).isEqualTo(4L);
        assertThat(batch.get(1).visibleJoinerCount()).isEqualTo(1L);
        assertThat(batch.get(1).joinedByViewer()).isTrue();

        List<UUID> maxAllowedBatch = new ArrayList<>();
        maxAllowedBatch.add(pingZeroJoiners);
        maxAllowedBatch.add(pingMixed);
        while (maxAllowedBatch.size() < 50) {
            maxAllowedBatch.add(UUID.randomUUID());
        }
        List<PingParticipationSummary> maxResult = inTransaction(() ->
                participantRepository.findParticipationSummaries(maxAllowedBatch, hostViewer)
        );
        assertThat(maxResult).hasSize(2);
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
                INSERT INTO user_profiles (user_id, username, created_at, updated_at)
                VALUES (:id, :username, :ts, :ts)
                """)
                .param("id", id)
                .param("username", "p." + id.toString().substring(0, 8))
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private UUID insertFriendship(UUID first, UUID second, Instant createdAt, Instant endedAt) {
        UUID id = UUID.randomUUID();
        UUID low = compareUnsigned(first, second) < 0 ? first : second;
        UUID high = low.equals(first) ? second : first;
        jdbcClient.sql("""
                INSERT INTO friendships
                    (id, user_low_id, user_high_id, created_at, ended_at, ended_by, end_reason)
                VALUES
                    (:id, :low, :high, :createdAt, :endedAt, :endedBy, :reason)
                """)
                .param("id", id)
                .param("low", low)
                .param("high", high)
                .param("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .param("endedAt", endedAt == null ? null : OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC))
                .param("endedBy", endedAt == null ? null : first)
                .param("reason", endedAt == null ? null : "UNFRIENDED")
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

    private static int compareUnsigned(UUID first, UUID second) {
        int msb = Long.compareUnsigned(first.getMostSignificantBits(), second.getMostSignificantBits());
        return msb != 0 ? msb : Long.compareUnsigned(first.getLeastSignificantBits(), second.getLeastSignificantBits());
    }

    private void inTransactionVoid(Runnable runnable) {
        transactionTemplate.executeWithoutResult(status -> runnable.run());
    }

    private <T> T inTransaction(Supplier<T> supplier) {
        return transactionTemplate.execute(status -> supplier.get());
    }
}
