package com.ping.backend.service;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingParticipant;
import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingRecipientRepository;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.UpdatePingCommand;
import com.ping.backend.support.MutableClock;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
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
import java.util.UUID;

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
@Import(PingCommandIntegrationTest.ClockConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class PingCommandIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00.123456Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock pingCommandIntegrationClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }

    @Autowired
    private PingService pingService;

    @Autowired
    private PingTransactionService pingTransactionService;

    @Autowired
    private PingRepository pingRepository;

    @Autowired
    private PingRecipientRepository pingRecipientRepository;

    @Autowired
    private PingParticipantRepository pingParticipantRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MutableClock clock;

    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        clock.setInstant(T0);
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
    void createAllFriendsPing_persistsPingWithoutRecipientsOrHostParticipantAndDerivesExpiresAt() {
        UUID creator = createUser("cmd_all", true, true);
        Instant startsAt = T0.plus(Duration.ofMinutes(45)).plusNanos(789);

        UUID pingId = pingService.createPing(creator, new CreatePingCommand(
                "  \u00A0Evening Coffee\u00A0 ",
                PingCategory.COFFEE,
                " \u00A0Roastery ",
                " \u00A0 ",
                PingAudienceType.ALL_FRIENDS,
                null,
                startsAt,
                1440,
                12
        ));

        Ping persisted = inTx(() -> pingRepository.findById(pingId).orElseThrow());
        assertThat(persisted.getCreatorId()).isEqualTo(creator);
        assertThat(persisted.getTitle()).isEqualTo("Evening Coffee");
        assertThat(persisted.getCategory()).isEqualTo(PingCategory.COFFEE);
        assertThat(persisted.getLocationText()).isEqualTo("Roastery");
        assertThat(persisted.getNote()).isNull();
        assertThat(persisted.getAudienceType()).isEqualTo(PingAudienceType.ALL_FRIENDS);
        assertThat(persisted.getCreatedAt()).isEqualTo(T0);
        assertThat(persisted.getUpdatedAt()).isEqualTo(T0);
        assertThat(persisted.getExpiresAt()).isEqualTo(T0.plus(Duration.ofHours(24)));
        assertThat(persisted.getStartsAt()).isEqualTo(T0.plus(Duration.ofMinutes(45)));
        assertThat(persisted.getMaxParticipants()).isEqualTo(12);
        assertThat(persisted.getStatus()).isEqualTo(PingStatus.ACTIVE);

        Long recipientCount = jdbcClient.sql("SELECT COUNT(*) FROM ping_recipients WHERE ping_id = :id")
                .param("id", pingId)
                .query(Long.class)
                .single();
        Long participantCount = jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingId)
                .query(Long.class)
                .single();
        assertThat(recipientCount).isZero();
        assertThat(participantCount).isZero();
    }

    @Test
    void createSelectedFriendsPing_bindsExactGenerationsAndRollsBackAtomicallyOnAnyFailure() {
        UUID creator = createUser("sel_host", true, true);
        UUID friendB = createUser("sel_b", true, true);
        UUID friendC = createUser("sel_c", true, true);
        UUID unverified = createUser("sel_unv", false, true);
        UUID blocked = createUser("sel_blk", true, true);
        UUID reFriended = createUser("sel_refriend", true, true);
        UUID endedOnly = createUser("sel_ended", true, true);

        UUID fAB = insertFriendship(creator, friendB, T0.minusSeconds(100), null);
        UUID fAC = insertFriendship(creator, friendC, T0.minusSeconds(100), null);
        insertFriendship(creator, unverified, T0.minusSeconds(100), null);
        insertFriendship(creator, blocked, T0.minusSeconds(100), null);
        insertBlock(blocked, creator);
        insertFriendship(creator, reFriended, T0.minusSeconds(100), T0.minusSeconds(10));
        UUID fReNew = insertFriendship(creator, reFriended, T0.minusSeconds(5), null);
        insertFriendship(creator, endedOnly, T0.minusSeconds(100), T0.minusSeconds(10));

        UUID pingId = pingService.createPing(creator, new CreatePingCommand(
                "Board Games",
                PingCategory.GAMING,
                null,
                "Bring snacks",
                PingAudienceType.SELECTED_FRIENDS,
                List.of(friendB, friendC, reFriended),
                null,
                120,
                4
        ));

        assertThat(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(pingId, friendB)).contains(fAB);
        assertThat(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(pingId, friendC)).contains(fAC);
        assertThat(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(pingId, reFriended)).contains(fReNew);

        PingRecipient recipientB = pingRecipientRepository.findRawByPingIdAndRecipientId(pingId, friendB).orElseThrow();
        assertThat(recipientB.getCreatedAt()).isEqualTo(T0);

        Long participants = jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingId)
                .query(Long.class)
                .single();
        assertThat(participants).isZero();

        Long pingsBeforeFailure = jdbcClient.sql("SELECT COUNT(*) FROM pings WHERE creator_id = :id")
                .param("id", creator)
                .query(Long.class)
                .single();
        Long recipientsBeforeFailure = jdbcClient.sql("SELECT COUNT(*) FROM ping_recipients WHERE ping_id = :id")
                .param("id", pingId)
                .query(Long.class)
                .single();

        for (UUID badRecipient : List.of(unverified, blocked, endedOnly)) {
            assertThatThrownBy(() -> pingService.createPing(creator, new CreatePingCommand(
                    "Atomic Check", PingCategory.OTHER, null, null,
                    PingAudienceType.SELECTED_FRIENDS, List.of(friendB, badRecipient), null, 30, null
            ))).isInstanceOfSatisfying(PingException.class, ex -> {
                assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE);
                assertThat(ex.getMessage()).doesNotContain(badRecipient.toString());
            });
        }

        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM pings WHERE creator_id = :id")
                .param("id", creator)
                .query(Long.class)
                .single()).isEqualTo(pingsBeforeFailure);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_recipients")
                .query(Long.class)
                .single()).isEqualTo(recipientsBeforeFailure);
    }

    @Test
    void editPing_enforcesPresenceAwarePatchNoOpImmutablesAndLifecycleBoundaries() {
        UUID creator = createUser("edit_host", true, true);
        UUID other = createUser("edit_other", true, true);

        UUID pingId = pingService.createPing(creator, new CreatePingCommand(
                "Study", PingCategory.STUDY, "Library", "Floor 3",
                PingAudienceType.ALL_FRIENDS, null, T0.plusSeconds(300), 60, 4
        ));

        clock.setInstant(T0.plusSeconds(120));
        pingService.editPing(creator, pingId, UpdatePingCommand.locationOnly("  \u00A0Room 4\u00A0 "));
        Ping afterFirst = inTx(() -> pingRepository.findById(pingId).orElseThrow());
        assertThat(afterFirst.getLocationText()).isEqualTo("Room 4");
        assertThat(afterFirst.getNote()).isEqualTo("Floor 3");
        assertThat(afterFirst.getUpdatedAt()).isEqualTo(T0.plusSeconds(120));

        clock.setInstant(T0.plusSeconds(240));
        pingService.editPing(creator, pingId, UpdatePingCommand.locationOnly("Room 4"));
        Ping afterNoOp = inTx(() -> pingRepository.findById(pingId).orElseThrow());
        assertThat(afterNoOp.getUpdatedAt()).isEqualTo(T0.plusSeconds(120));

        clock.setInstant(T0.plusSeconds(300));
        pingService.editPing(creator, pingId, UpdatePingCommand.noteOnly(null));
        Ping afterClear = inTx(() -> pingRepository.findById(pingId).orElseThrow());
        assertThat(afterClear.getLocationText()).isEqualTo("Room 4");
        assertThat(afterClear.getNote()).isNull();
        assertThat(afterClear.getTitle()).isEqualTo("Study");
        assertThat(afterClear.getExpiresAt()).isEqualTo(T0.plus(Duration.ofMinutes(60)));
        assertThat(afterClear.getUpdatedAt()).isEqualTo(T0.plusSeconds(300));

        assertThatThrownBy(() -> pingService.editPing(other, pingId, UpdatePingCommand.locationOnly("Hack")))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));

        clock.setInstant(T0.plusSeconds(180));
        assertThatThrownBy(() -> pingService.editPing(creator, pingId, UpdatePingCommand.locationOnly("Regressed")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(inTx(() -> pingRepository.findById(pingId).orElseThrow()).getLocationText())
                .isEqualTo("Room 4");

        clock.setInstant(T0.plus(Duration.ofMinutes(60)));
        assertThatThrownBy(() -> pingService.editPing(creator, pingId, UpdatePingCommand.locationOnly("Late")))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
    }

    @Test
    void cancelPing_supportsProtectiveUnverifiedCreatorIdempotencyAndPreservesChildren() {
        UUID creator = createUser("can_host", true, true);
        UUID friend = createUser("can_friend", true, true);
        UUID f1 = insertFriendship(creator, friend, T0.minusSeconds(60), null);

        UUID pingId = pingService.createPing(creator, new CreatePingCommand(
                "Movies", PingCategory.MOVIES, null, null,
                PingAudienceType.SELECTED_FRIENDS, List.of(friend), null, 60, 5
        ));
        inTx(() -> {
            pingParticipantRepository.persist(PingParticipant.join(
                    UUID.randomUUID(), pingId, friend, f1, T0.plusSeconds(10)
            ));
            pingParticipantRepository.flush();
            return null;
        });

        assertThatThrownBy(() -> pingService.cancelPing(friend, pingId))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));

        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", creator).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", creator).update();

        clock.setInstant(T0.plusSeconds(200));
        pingService.cancelPing(creator, pingId);
        Ping cancelled = inTx(() -> pingRepository.findById(pingId).orElseThrow());
        assertThat(cancelled.getStatus()).isEqualTo(PingStatus.CANCELLED);
        assertThat(cancelled.getCancelledAt()).isEqualTo(T0.plusSeconds(200));
        assertThat(cancelled.getUpdatedAt()).isEqualTo(T0.plusSeconds(200));

        clock.setInstant(T0.plus(Duration.ofHours(3)));
        pingService.cancelPing(creator, pingId);
        Ping repeated = inTx(() -> pingRepository.findById(pingId).orElseThrow());
        assertThat(repeated.getCancelledAt()).isEqualTo(T0.plusSeconds(200));
        assertThat(repeated.getUpdatedAt()).isEqualTo(T0.plusSeconds(200));

        assertThat(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(pingId, friend)).contains(f1);
        assertThat(pingParticipantRepository.findRawParticipationState(pingId, friend)).isPresent();

        UUID activePingId = pingService.createPing(friend, new CreatePingCommand(
                "Expired Later", PingCategory.OTHER, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 30, null
        ));
        clock.setInstant(T0.plus(Duration.ofHours(4)));
        assertThatThrownBy(() -> pingService.cancelPing(friend, activePingId))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));

        assertThatThrownBy(() -> pingService.cancelPing(UUID.randomUUID(), activePingId))
                .isInstanceOf(CurrentUserNotFoundException.class);
    }

    @Test
    void transactionBoundaries_enforcePropagationNeverReadCommittedWriteAndCleanPreLockContext() {
        UUID creator = createUser("tx_host", true, true);
        UUID pingId = pingService.createPing(creator, new CreatePingCommand(
                "Tx Boundary", PingCategory.OTHER, "A", "B",
                PingAudienceType.ALL_FRIENDS, null, null, 30, null
        ));

        TransactionTemplate readCommittedTx = new TransactionTemplate(transactionManager);
        readCommittedTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        assertThatThrownBy(() -> readCommittedTx.executeWithoutResult(status ->
                pingService.cancelPing(creator, pingId)
        )).isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate readOnlyTx = new TransactionTemplate(transactionManager);
        readOnlyTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        readOnlyTx.setReadOnly(true);
        assertThatThrownBy(() -> readOnlyTx.executeWithoutResult(status ->
                pingTransactionService.cancelPing(creator, pingId)
        )).isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate repeatableReadTx = new TransactionTemplate(transactionManager);
        repeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThatThrownBy(() -> repeatableReadTx.executeWithoutResult(status ->
                pingTransactionService.editPing(creator, pingId, UpdatePingCommand.locationOnly("X"))
        )).isInstanceOf(IllegalTransactionStateException.class);

        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        clock.setInstant(T0.plusSeconds(30));
        pingService.editPing(creator, pingId, UpdatePingCommand.locationOnly("Clean Edit"));
        assertThat(statistics.getEntityLoadCount()).isLessThanOrEqualTo(1);
    }

    private UUID createUser(String prefix, boolean verified, boolean profile) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(T0, ZoneOffset.UTC);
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
                .param("verifiedAt", verified ? ts : null)
                .update();
        if (profile) {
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

    private void insertBlock(UUID blocker, UUID blocked) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blocker, :blocked, :ts)
                """)
                .param("blocker", blocker)
                .param("blocked", blocked)
                .param("ts", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .update();
    }

    private <T> T inTx(java.util.function.Supplier<T> action) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        return tx.execute(status -> action.get());
    }
}
