package com.ping.backend.service;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingParticipant;
import com.ping.backend.entity.PingParticipantStatus;
import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.PingHeader;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingRecipientRepository;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.service.model.PingAudienceAuthorization;
import com.ping.backend.service.model.ProtectiveParticipationAssessment;
import com.ping.backend.service.model.ProtectiveParticipationStatus;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class PingAuthorizationFoundationIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant BASE_TIME =
            Instant.parse("2026-06-01T12:00:00.123456Z");

    private static final Instant EXPIRES_AT =
            BASE_TIME.plus(Duration.ofHours(2));

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private PingActorAuthorizationService actorAuthorizationService;

    @Autowired
    private PingAccessAuthorizationService accessAuthorizationService;

    @Autowired
    private PingOperationTime pingOperationTime;

    @Autowired
    private PingRepository pingRepository;

    @Autowired
    private PingRecipientRepository pingRecipientRepository;

    @Autowired
    private PingParticipantRepository pingParticipantRepository;

    private TransactionTemplate readCommittedTx;
    private TransactionTemplate repeatableReadTx;
    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        readCommittedTx = new TransactionTemplate(transactionManager);
        readCommittedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        repeatableReadTx = new TransactionTemplate(transactionManager);
        repeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        repeatableReadTx.setReadOnly(true);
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
    void actorAndHostEligibility_distinguishesMissingUnverifiedProfilelessAndAvoidsEntityLoads() {
        UUID missingUserId = UUID.randomUUID();
        UUID unverifiedUserId = createUser("auth_unverified", false, true);
        UUID noProfileUserId = createUser("auth_noprofile", true, false);
        UUID eligibleUserId = createUser("auth_eligible", true, true);

        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        assertThatThrownBy(() -> actorAuthorizationService.requireExistingActor(missingUserId))
                .isInstanceOf(CurrentUserNotFoundException.class);
        assertThatThrownBy(() -> actorAuthorizationService.requireSociallyEligibleActor(missingUserId))
                .isInstanceOf(CurrentUserNotFoundException.class);

        assertThatCode(() -> actorAuthorizationService.requireExistingActor(unverifiedUserId))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> actorAuthorizationService.requireSociallyEligibleActor(unverifiedUserId))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE)
                );
        assertThat(actorAuthorizationService.isHostSociallyEligible(unverifiedUserId)).isFalse();

        assertThatCode(() -> actorAuthorizationService.requireExistingActor(noProfileUserId))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> actorAuthorizationService.requireSociallyEligibleActor(noProfileUserId))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE)
                );
        assertThat(actorAuthorizationService.isHostSociallyEligible(noProfileUserId)).isFalse();

        assertThatCode(() -> actorAuthorizationService.requireSociallyEligibleActor(eligibleUserId))
                .doesNotThrowAnyException();
        assertThat(actorAuthorizationService.isHostSociallyEligible(eligibleUserId)).isTrue();

        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", eligibleUserId)
                .update();
        assertThatThrownBy(() -> actorAuthorizationService.requireSociallyEligibleActor(eligibleUserId))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE)
                );
        assertThat(actorAuthorizationService.isHostSociallyEligible(eligibleUserId)).isFalse();
        assertThat(statistics.getEntityLoadCount()).isZero();

        Instant now = pingOperationTime.captureNow();
        assertThat(now).isEqualTo(now.truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void audienceAndGenerationPinning_enforcesHostEligibilityRefriendingAndBlocksWithoutEntityLoads() {
        UUID creator = createUser("aud_host", true, true);
        UUID allFriend = createUser("aud_all_friend", true, true);
        UUID invitedFriend = createUser("aud_invited", true, true);
        UUID uninvitedFriend = createUser("aud_uninvited", true, true);

        UUID f1All = insertFriendship(creator, allFriend, BASE_TIME.minusSeconds(120), null);
        UUID f1Selected = insertFriendship(creator, invitedFriend, BASE_TIME.minusSeconds(120), null);
        insertFriendship(creator, uninvitedFriend, BASE_TIME.minusSeconds(120), null);

        UUID allPingId = UUID.randomUUID();
        UUID selectedPingId = UUID.randomUUID();

        inTxVoid(readCommittedTx, () -> {
            pingRepository.persist(Ping.create(
                    allPingId, creator, "All Friends", PingCategory.COFFEE, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, 5, BASE_TIME
            ));
            pingRepository.persist(Ping.create(
                    selectedPingId, creator, "Selected Friends", PingCategory.FOOD, null, null,
                    PingAudienceType.SELECTED_FRIENDS, null, EXPIRES_AT, 5, BASE_TIME
            ));
            pingRecipientRepository.persist(
                    PingRecipient.create(selectedPingId, invitedFriend, f1Selected, BASE_TIME)
            );
            pingRepository.flush();
            pingRecipientRepository.flush();
        });

        PingHeader allHeader = new PingHeader(
                allPingId, creator, PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE, EXPIRES_AT, 5
        );
        PingHeader selectedHeader = new PingHeader(
                selectedPingId, creator, PingAudienceType.SELECTED_FRIENDS, PingStatus.ACTIVE, EXPIRES_AT, 5
        );

        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        Optional<PingAudienceAuthorization> creatorAuth = inTx(repeatableReadTx, () ->
                accessAuthorizationService.authorizePreLockAudience(allHeader, creator)
        );
        assertThat(creatorAuth).contains(
                PingAudienceAuthorization.creator(allPingId, creator, PingAudienceType.ALL_FRIENDS)
        );

        assertThat(inTx(repeatableReadTx, () ->
                accessAuthorizationService.authorizePreLockAudience(allHeader, allFriend)))
                .contains(PingAudienceAuthorization.friend(allPingId, creator, PingAudienceType.ALL_FRIENDS, f1All));
        assertThat(inTx(repeatableReadTx, () ->
                accessAuthorizationService.authorizePreLockAudience(selectedHeader, invitedFriend)))
                .contains(PingAudienceAuthorization.friend(selectedPingId, creator, PingAudienceType.SELECTED_FRIENDS, f1Selected));
        assertThat(inTx(repeatableReadTx, () ->
                accessAuthorizationService.authorizePreLockAudience(selectedHeader, uninvitedFriend)))
                .isEmpty();

        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndAuthorizeJoinRelationship(allHeader, allFriend, f1All)))
                .isTrue();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndAuthorizeJoinRelationship(selectedHeader, invitedFriend, f1Selected)))
                .isTrue();

        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", creator)
                .update();

        assertThat(accessAuthorizationService.authorizePreLockAudience(allHeader, allFriend)).isEmpty();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndAuthorizeJoinRelationship(allHeader, allFriend, f1All)))
                .isFalse();
        assertThat(accessAuthorizationService.isPinnedRelationshipActiveAndUnblocked(creator, allFriend, f1All))
                .isTrue();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndVerifyPinnedGeneration(creator, allFriend, f1All)))
                .isTrue();

        jdbcClient.sql("UPDATE users SET email_verified_at = :ts WHERE id = :id")
                .param("ts", OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC))
                .param("id", creator)
                .update();

        endFriendship(f1All, creator, BASE_TIME.plusSeconds(10));
        UUID f2All = insertFriendship(creator, allFriend, BASE_TIME.plusSeconds(20), null);

        endFriendship(f1Selected, creator, BASE_TIME.plusSeconds(10));
        insertFriendship(creator, invitedFriend, BASE_TIME.plusSeconds(20), null);

        assertThat(accessAuthorizationService.isPinnedRelationshipActiveAndUnblocked(creator, allFriend, f1All))
                .isFalse();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndVerifyPinnedGeneration(creator, allFriend, f1All)))
                .isFalse();
        assertThat(accessAuthorizationService.authorizePreLockAudience(allHeader, allFriend))
                .contains(PingAudienceAuthorization.friend(allPingId, creator, PingAudienceType.ALL_FRIENDS, f2All));

        assertThat(accessAuthorizationService.authorizePreLockAudience(selectedHeader, invitedFriend)).isEmpty();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndAuthorizeJoinRelationship(selectedHeader, invitedFriend, f1Selected)))
                .isFalse();
        assertThat(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(selectedPingId, invitedFriend))
                .contains(f1Selected);

        insertBlock(allFriend, creator);
        assertThat(accessAuthorizationService.isPinnedRelationshipActiveAndUnblocked(creator, allFriend, f2All))
                .isFalse();
        assertThat(accessAuthorizationService.authorizePreLockAudience(allHeader, allFriend)).isEmpty();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndVerifyPinnedGeneration(creator, allFriend, f2All)))
                .isFalse();

        assertThat(statistics.getEntityLoadCount()).isZero();
    }

    @Test
    void protectiveParticipationAndMandatoryTransaction_enforcesProtectiveLeaveSemantics() {
        UUID creator = createUser("prot_host", false, false);
        UUID joiner = createUser("prot_joiner", false, false);
        UUID blockedJoiner = createUser("prot_blocked", false, false);

        UUID f1 = insertFriendship(creator, joiner, BASE_TIME.minusSeconds(120), null);
        UUID fBlocked = insertFriendship(creator, blockedJoiner, BASE_TIME.minusSeconds(120), null);

        UUID pingId = UUID.randomUUID();
        UUID participantId = UUID.randomUUID();
        UUID blockedParticipantId = UUID.randomUUID();

        inTxVoid(readCommittedTx, () -> {
            pingRepository.persist(Ping.create(
                    pingId, creator, "Protective Ping", PingCategory.OTHER, null, null,
                    PingAudienceType.ALL_FRIENDS, null, EXPIRES_AT, 5, BASE_TIME
            ));
            pingRepository.flush();
        });

        PingHeader header = new PingHeader(
                pingId, creator, PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE, EXPIRES_AT, 5
        );

        assertThatThrownBy(() ->
                accessAuthorizationService.lockAndVerifyPinnedGeneration(creator, joiner, f1))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() ->
                accessAuthorizationService.lockAndAuthorizeJoinRelationship(header, creator, f1))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() ->
                accessAuthorizationService.lockAndRevalidateProtectiveParticipation(pingId, creator, joiner, f1))
                .isInstanceOf(IllegalTransactionStateException.class);

        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();
        statistics.clear();

        assertThat(accessAuthorizationService.assessProtectiveParticipation(pingId, creator, joiner))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.MISSING, null, null));

        inTxVoid(readCommittedTx, () -> {
            pingParticipantRepository.persist(PingParticipant.join(
                    participantId, pingId, joiner, f1, BASE_TIME.plusSeconds(5)
            ));
            pingParticipantRepository.persist(PingParticipant.join(
                    blockedParticipantId, pingId, blockedJoiner, fBlocked, BASE_TIME.plusSeconds(5)
            ));
            pingParticipantRepository.flush();
        });

        statistics.clear();

        assertThat(accessAuthorizationService.assessProtectiveParticipation(pingId, creator, joiner))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.VALID_JOINED, participantId, f1));
        assertThat(accessAuthorizationService.hasValidJoinedParticipation(pingId, joiner)).isTrue();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndRevalidateProtectiveParticipation(pingId, creator, joiner, f1)))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.VALID_JOINED, participantId, f1));

        jdbcClient.sql("""
                UPDATE ping_participants
                SET status = 'LEFT',
                    left_at = :ts,
                    updated_at = :ts
                WHERE id = :id
                """)
                .param("ts", OffsetDateTime.ofInstant(BASE_TIME.plusSeconds(10), ZoneOffset.UTC))
                .param("id", participantId)
                .update();

        assertThat(accessAuthorizationService.assessProtectiveParticipation(pingId, creator, joiner))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.VALID_LEFT, participantId, f1));
        assertThat(accessAuthorizationService.hasValidJoinedParticipation(pingId, joiner)).isFalse();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndRevalidateProtectiveParticipation(pingId, creator, joiner, f1)))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.VALID_LEFT, participantId, f1));

        endFriendship(f1, creator, BASE_TIME.plusSeconds(15));
        UUID f2 = insertFriendship(creator, joiner, BASE_TIME.plusSeconds(20), null);

        assertThat(accessAuthorizationService.assessProtectiveParticipation(pingId, creator, joiner))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.REVOKED, participantId, f1));
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndRevalidateProtectiveParticipation(pingId, creator, joiner, f1)))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.REVOKED, participantId, f1));

        jdbcClient.sql("UPDATE ping_participants SET friendship_id = :f2 WHERE id = :id")
                .param("f2", f2)
                .param("id", participantId)
                .update();
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndRevalidateProtectiveParticipation(pingId, creator, joiner, f1)))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.REVOKED, participantId, f1));

        insertBlock(creator, blockedJoiner);
        assertThat(accessAuthorizationService.assessProtectiveParticipation(pingId, creator, blockedJoiner))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.REVOKED, blockedParticipantId, fBlocked));
        assertThat(inTx(readCommittedTx, () ->
                accessAuthorizationService.lockAndRevalidateProtectiveParticipation(pingId, creator, blockedJoiner, fBlocked)))
                .isEqualTo(new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.REVOKED, blockedParticipantId, fBlocked));

        assertThat(statistics.getEntityLoadCount()).isZero();
    }

    private UUID createUser(String prefix, boolean verified, boolean createProfile) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC);
        OffsetDateTime verifiedAt = verified ? ts : null;
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', :name, :ts, :ts, :verifiedAt)
                """)
                .param("id", id)
                .param("email", prefix + "-" + id + "@example.com")
                .param("name", prefix)
                .param("ts", ts)
                .param("verifiedAt", verifiedAt)
                .update();

        if (createProfile) {
            jdbcClient.sql("""
                    INSERT INTO user_profiles (user_id, username, created_at, updated_at)
                    VALUES (:id, :username, :ts, :ts)
                    """)
                    .param("id", id)
                    .param("username", ("u_" + prefix + "_" + id.toString().substring(0, 6)).toLowerCase())
                    .param("ts", ts)
                    .update();
        }
        createdUserIds.add(id);
        return id;
    }

    private UUID insertFriendship(UUID userA, UUID userB, Instant createdAt, Instant endedAt) {
        UserPair pair = UserPair.of(userA, userB);
        UUID id = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO friendships
                    (id, user_low_id, user_high_id, created_at, ended_at, ended_by, end_reason)
                VALUES
                    (:id, :low, :high, :createdAt, :endedAt, :endedBy, :reason)
                """)
                .param("id", id)
                .param("low", pair.lowId())
                .param("high", pair.highId())
                .param("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .param("endedAt", endedAt == null ? null : OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC))
                .param("endedBy", endedAt == null ? null : userA)
                .param("reason", endedAt == null ? null : "UNFRIENDED")
                .update();
        return id;
    }

    private void endFriendship(UUID friendshipId, UUID endedBy, Instant endedAt) {
        jdbcClient.sql("""
                UPDATE friendships
                SET ended_at = :endedAt,
                    ended_by = :endedBy,
                    end_reason = 'UNFRIENDED'
                WHERE id = :id
                """)
                .param("endedAt", OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC))
                .param("endedBy", endedBy)
                .param("id", friendshipId)
                .update();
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

    private <T> T inTx(TransactionTemplate template, Supplier<T> action) {
        return template.execute(status -> action.get());
    }

    private void inTxVoid(TransactionTemplate template, Runnable action) {
        template.executeWithoutResult(status -> action.run());
    }
}
