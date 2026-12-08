package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingParticipantStatus;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.service.model.CreatePingCommand;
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
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(PingParticipationIntegrationTest.ClockConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class PingParticipationIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00.123456Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {
        @Bean
        @Primary
        MutableClock pingParticipationClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }

    @Autowired
    private PingService pingService;
    @Autowired
    private PingTransactionService pingTransactionService;
    @Autowired
    private JdbcClient jdbcClient;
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
    void cleanup() {
        for (UUID id : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :id").param("id", id).update();
        }
        createdUserIds.clear();
    }

    @Test
    void join_firstIdempotentLeaveRejoinPersistExactGenerationWithoutCreatorRowOrLifetimeChange() {
        UUID host = user("jn_host");
        UUID b = user("jn_b");
        UUID f1 = friendship(host, b, T0.minusSeconds(60), null);
        UUID pingId = allFriendsPing(host, 3);
        Instant expires = row(pingId).expiresAt();

        clock.setInstant(T0.plusSeconds(10));
        pingService.joinPing(b, pingId);
        ParticipantRow first = participant(pingId, b);
        assertThat(first.status()).isEqualTo("JOINED");
        assertThat(first.friendshipId()).isEqualTo(f1);
        assertThat(first.joinedAt()).isEqualTo(T0.plusSeconds(10));
        assertThat(first.updatedAt()).isEqualTo(T0.plusSeconds(10));
        assertThat(participantCount(pingId, host)).isZero();

        clock.setInstant(T0.plusSeconds(20));
        pingService.joinPing(b, pingId);
        assertThat(participant(pingId, b)).isEqualTo(first);

        clock.setInstant(T0.plusSeconds(30));
        pingService.leavePing(b, pingId);
        ParticipantRow left = participant(pingId, b);
        assertThat(left.status()).isEqualTo("LEFT");
        assertThat(left.leftAt()).isEqualTo(T0.plusSeconds(30));
        assertThat(left.friendshipId()).isEqualTo(f1);

        clock.setInstant(T0.plusSeconds(40));
        pingService.leavePing(b, pingId);
        assertThat(participant(pingId, b)).isEqualTo(left);

        clock.setInstant(T0.plusSeconds(50));
        pingService.joinPing(b, pingId);
        ParticipantRow rejoined = participant(pingId, b);
        assertThat(rejoined.id()).isEqualTo(first.id());
        assertThat(rejoined.status()).isEqualTo("JOINED");
        assertThat(rejoined.joinedAt()).isEqualTo(T0.plusSeconds(50));
        assertThat(rejoined.leftAt()).isNull();
        assertThat(participantCount(pingId, null)).isEqualTo(1);
        assertThat(row(pingId).expiresAt()).isEqualTo(expires);

        assertThatThrownBy(() -> pingService.joinPing(host, pingId)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.CREATOR_CANNOT_JOIN));
        assertThatThrownBy(() -> pingService.leavePing(host, pingId)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.CREATOR_CANNOT_LEAVE));
        assertThatThrownBy(() -> pingService.joinPing(UUID.randomUUID(), pingId))
                .isInstanceOf(CurrentUserNotFoundException.class);
        assertThatThrownBy(() -> pingService.leavePing(UUID.randomUUID(), pingId))
                .isInstanceOf(CurrentUserNotFoundException.class);
        assertThatThrownBy(() -> pingService.joinPing(b, UUID.randomUUID())).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
    }

    @Test
    void join_selectedInvitationNeverRestoredAndAllFriendsRevokedJoinedRowRejoinsUnderNewGeneration() {
        UUID host = user("sel_host");
        UUID invited = user("sel_inv");
        UUID outsider = user("sel_out");
        UUID allB = user("sel_all");
        UUID f1 = friendship(host, invited, T0.minusSeconds(60), null);
        friendship(host, outsider, T0.minusSeconds(60), null);
        UUID fAll1 = friendship(host, allB, T0.minusSeconds(60), null);

        UUID selectedPing = pingService.createPing(host, new CreatePingCommand("Selected", PingCategory.FOOD, null,
                null, PingAudienceType.SELECTED_FRIENDS, List.of(invited), null, 60, 5));
        UUID allPing = allFriendsPing(host, 5);

        clock.setInstant(T0.plusSeconds(5));
        pingService.joinPing(invited, selectedPing);
        assertThat(participant(selectedPing, invited).friendshipId()).isEqualTo(f1);
        assertNotAccessible(() -> pingService.joinPing(outsider, selectedPing));
        assertNotAccessible(() -> pingService.leavePing(outsider, selectedPing));
        pingService.joinPing(allB, allPing);
        UUID allParticipantId = participant(allPing, allB).id();

        endFriendship(f1, host, T0.plusSeconds(6));
        endFriendship(fAll1, host, T0.plusSeconds(6));
        friendship(host, invited, T0.plusSeconds(7), null);
        UUID fAll2 = friendship(host, allB, T0.plusSeconds(7), null);

        clock.setInstant(T0.plusSeconds(10));
        assertNotAccessible(() -> pingService.joinPing(invited, selectedPing));
        assertNotAccessible(() -> pingService.leavePing(invited, selectedPing));
        assertThat(participant(selectedPing, invited).friendshipId()).isEqualTo(f1);
        assertThat(participant(selectedPing, invited).status()).isEqualTo("JOINED");
        assertThat(jdbcClient.sql("SELECT friendship_id FROM ping_recipients WHERE ping_id = :id")
                .param("id", selectedPing).query(UUID.class).single()).isEqualTo(f1);

        assertNotAccessible(() -> pingService.leavePing(allB, allPing));
        pingService.joinPing(allB, allPing);
        ParticipantRow rejoined = participant(allPing, allB);
        assertThat(rejoined.id()).isEqualTo(allParticipantId);
        assertThat(rejoined.friendshipId()).isEqualTo(fAll2);
        assertThat(rejoined.status()).isEqualTo("JOINED");
        assertThat(participantCount(allPing, null)).isEqualTo(1);
    }

    @Test
    void capacity_authoritativeSeatsNeverResurrectOrOverbookAndProtectiveLeaveReleasesSeat() {
        UUID a = user("cap_a");
        UUID b = user("cap_b");
        UUID c = user("cap_c");
        UUID d = user("cap_d");
        UUID e = user("cap_e");
        UUID fB1 = friendship(a, b, T0.minusSeconds(60), null);
        friendship(a, c, T0.minusSeconds(60), null);
        friendship(a, d, T0.minusSeconds(60), null);
        friendship(a, e, T0.minusSeconds(60), null);
        UUID pingId = allFriendsPing(a, 3);

        clock.setInstant(T0.plusSeconds(5));
        pingService.joinPing(b, pingId);
        pingService.joinPing(c, pingId);
        assertFull(() -> pingService.joinPing(d, pingId));
        pingService.joinPing(c, pingId);
        assertThat(authoritativeSeats(pingId)).isEqualTo(3);

        endFriendship(fB1, a, T0.plusSeconds(6));
        assertThat(authoritativeSeats(pingId)).isEqualTo(2);
        pingService.joinPing(d, pingId);
        assertThat(authoritativeSeats(pingId)).isEqualTo(3);
        friendship(a, b, T0.plusSeconds(7), null);
        assertFull(() -> pingService.joinPing(b, pingId));
        assertThat(authoritativeSeats(pingId)).isEqualTo(3);

        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", c).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", d).update();
        insertBlock(c, d);
        assertThat(authoritativeSeats(pingId)).isEqualTo(3);
        assertFull(() -> pingService.joinPing(e, pingId));

        clock.setInstant(T0.plusSeconds(20));
        pingService.leavePing(c, pingId);
        assertThat(authoritativeSeats(pingId)).isEqualTo(2);
        assertThat(participant(pingId, c).status()).isEqualTo("LEFT");
        pingService.leavePing(d, pingId);
        assertThat(authoritativeSeats(pingId)).isEqualTo(1);
        pingService.joinPing(e, pingId);
        assertThat(authoritativeSeats(pingId)).isEqualTo(2);
        assertThat(participantCount(pingId, a)).isZero();
    }

    @Test
    void protectiveLeave_worksWithoutEligibilityAndRespectsTerminalAndRevocationRules() {
        UUID host = user("lv_host");
        UUID joiner = user("lv_joiner");
        UUID never = user("lv_never");
        UUID blocked = user("lv_blocked");
        UUID friendJ = friendship(host, joiner, T0.minusSeconds(60), null);
        friendship(host, never, T0.minusSeconds(60), null);
        friendship(host, blocked, T0.minusSeconds(60), null);
        UUID pingId = allFriendsPing(host, 4);

        clock.setInstant(T0.plusSeconds(5));
        pingService.joinPing(joiner, pingId);
        pingService.joinPing(blocked, pingId);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id IN (:a, :b)")
                .param("a", joiner).param("b", host).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", joiner).update();

        assertNotAccessible(() -> pingService.leavePing(never, pingId));
        assertNotAccessible(() -> pingService.leavePing(joiner, UUID.randomUUID()));

        clock.setInstant(T0.plusSeconds(10));
        pingService.leavePing(joiner, pingId);
        ParticipantRow left = participant(pingId, joiner);
        assertThat(left.status()).isEqualTo("LEFT");
        assertThat(left.friendshipId()).isEqualTo(friendJ);
        clock.setInstant(T0.plusSeconds(15));
        pingService.leavePing(joiner, pingId);
        assertThat(participant(pingId, joiner)).isEqualTo(left);

        insertBlock(host, blocked);
        ParticipantRow blockedBefore = participant(pingId, blocked);
        assertNotAccessible(() -> pingService.leavePing(blocked, pingId));
        assertThat(participant(pingId, blocked)).isEqualTo(blockedBefore);

        UUID other = user("lv_other");
        friendship(host, other, T0.minusSeconds(60), null);
        jdbcClient.sql("UPDATE users SET email_verified_at = :ts WHERE id = :id")
                .param("ts", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC)).param("id", host).update();
        clock.setInstant(T0.plusSeconds(20));
        pingService.joinPing(other, pingId);
        long rowsBeforeTerminal = participantCount(pingId, null);

        clock.setInstant(T0.plus(Duration.ofHours(2)));
        assertThat(row(pingId).status()).isEqualTo(PingStatus.ACTIVE.name());
        assertNotAccessible(() -> pingService.leavePing(joiner, pingId));
        assertThatThrownBy(() -> pingService.leavePing(other, pingId)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
        assertThat(participant(pingId, other).status()).isEqualTo("JOINED");
        assertThat(participantCount(pingId, null)).isEqualTo(rowsBeforeTerminal);
    }

    @Test
    void join_terminalAccessDependsOnValidJoinedAndExpiryUsesOperationTime() {
        UUID host = user("tm_host");
        UUID joined = user("tm_joined");
        UUID left = user("tm_left");
        UUID never = user("tm_never");
        friendship(host, joined, T0.minusSeconds(60), null);
        friendship(host, left, T0.minusSeconds(60), null);
        friendship(host, never, T0.minusSeconds(60), null);
        UUID cancelled = allFriendsPing(host, 5);
        UUID expiring = allFriendsPing(host, 5);

        clock.setInstant(T0.plusSeconds(5));
        for (UUID p : List.of(cancelled, expiring)) {
            pingService.joinPing(joined, p);
            pingService.joinPing(left, p);
            pingService.leavePing(left, p);
        }
        clock.setInstant(T0.plusSeconds(30));
        pingService.cancelPing(host, cancelled);

        clock.setInstant(T0.plusSeconds(40));
        assertNotAccessible(() -> pingService.joinPing(never, cancelled));
        assertNotAccessible(() -> pingService.joinPing(left, cancelled));
        assertThatThrownBy(() -> pingService.joinPing(joined, cancelled)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));

        clock.setInstant(row(expiring).expiresAt());
        assertNotAccessible(() -> pingService.joinPing(never, expiring));
        assertNotAccessible(() -> pingService.joinPing(left, expiring));
        assertThatThrownBy(() -> pingService.joinPing(joined, expiring)).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
        assertThat(participant(expiring, joined).status()).isEqualTo("JOINED");
        assertThat(participant(cancelled, joined).status()).isEqualTo("JOINED");

        clock.setInstant(T0.minusSeconds(1));
        UUID live = allFriendsPing(host, 5);
        clock.setInstant(T0.minusSeconds(100));
        assertThatThrownBy(() -> pingService.joinPing(never, live)).isInstanceOf(IllegalStateException.class);
        assertThat(participantCount(live, never)).isZero();
    }

    @Test
    void transactionGuard_enforcesFacadeNeverAndStrictReadCommittedWriteWorkerContext() {
        UUID host = user("tg_host");
        UUID b = user("tg_b");
        friendship(host, b, T0.minusSeconds(60), null);
        UUID pingId = allFriendsPing(host, 3);

        TransactionTemplate readCommitted = new TransactionTemplate(transactionManager);
        readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> readCommitted.executeWithoutResult(s -> pingService.joinPing(b, pingId)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> readCommitted.executeWithoutResult(s -> pingService.leavePing(b, pingId)))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate defaultIsolation = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> defaultIsolation.executeWithoutResult(s -> pingTransactionService.joinPing(b, pingId)))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate readOnly = new TransactionTemplate(transactionManager);
        readOnly.setReadOnly(true);
        readOnly.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> readOnly.executeWithoutResult(s -> pingTransactionService.leavePing(b, pingId)))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionTemplate repeatable = new TransactionTemplate(transactionManager);
        repeatable.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        assertThatThrownBy(() -> repeatable.executeWithoutResult(s -> pingTransactionService.cancelPing(host, pingId)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(participantCount(pingId, null)).isZero();

        readCommitted.setReadOnly(false);
        readCommitted.executeWithoutResult(s -> pingTransactionService.joinPing(b, pingId));
        assertThat(participant(pingId, b).status()).isEqualTo("JOINED");
        pingService.cancelPing(host, pingId);
        assertThat(row(pingId).status()).isEqualTo("CANCELLED");
    }

    @Test
    void preliminaryExpiredGate_rejectsKnownInaccessibleBeforeLockWaitWhileAdmittingValidJoined()
            throws Exception {
        UUID host = user("pg_host");
        UUID never = user("pg_never");
        UUID leftActor = user("pg_left");
        UUID validJoined = user("pg_joined");
        friendship(host, never, T0.minusSeconds(60), null);
        friendship(host, leftActor, T0.minusSeconds(60), null);
        friendship(host, validJoined, T0.minusSeconds(60), null);

        UUID expiredPing = allFriendsPing(host, 5);
        clock.setInstant(T0.plusSeconds(5));
        pingService.joinPing(leftActor, expiredPing);
        pingService.joinPing(validJoined, expiredPing);
        clock.setInstant(T0.plusSeconds(10));
        pingService.leavePing(leftActor, expiredPing);

        clock.setInstant(row(expiredPing).expiresAt());

        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService executor =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        java.util.concurrent.Future<?> holder = executor.submit(() -> {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.executeWithoutResult(s -> {
                jdbcClient.sql("SELECT id FROM pings WHERE id = :id FOR UPDATE")
                        .param("id", expiredPing)
                        .query(UUID.class)
                        .single();
                locked.countDown();
                try {
                    assertThat(release.await(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while holding pings FOR UPDATE lock", e);
                }
            });
        });

        try {
            assertThat(locked.await(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

            assertNotAccessible(() -> pingService.joinPing(never, expiredPing));
            assertNotAccessible(() -> pingService.joinPing(leftActor, expiredPing));
            assertNotAccessible(() -> pingService.leavePing(leftActor, expiredPing));

            assertThatThrownBy(() -> pingService.joinPing(validJoined, expiredPing))
                    .isInstanceOf(PingLockContentionException.class);
        } finally {
            release.countDown();
            holder.get(15, java.util.concurrent.TimeUnit.SECONDS);
            executor.shutdownNow();
        }

        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", validJoined)
                .update();
        assertThatThrownBy(() -> pingService.leavePing(validJoined, expiredPing))
                .isInstanceOfSatisfying(PingException.class, ex ->
                        assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE));
    }

    private void assertNotAccessible(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE));
    }

    private void assertFull(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_FULL));
    }

    private UUID allFriendsPing(UUID host, Integer capacity) {
        return pingService.createPing(host, new CreatePingCommand("Ping", PingCategory.OTHER, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, capacity));
    }

    private long authoritativeSeats(UUID pingId) {
        return 1 + jdbcClient.sql("""
                SELECT COUNT(*) FROM ping_participants pp
                JOIN pings pg ON pg.id = pp.ping_id
                JOIN friendships f ON f.id = pp.friendship_id
                WHERE pp.ping_id = :id AND pp.status = 'JOINED' AND pp.user_id <> pg.creator_id
                  AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
                  AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
                  AND f.ended_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM user_blocks b
                      WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = pp.user_id)
                         OR (b.blocker_id = pp.user_id AND b.blocked_id = pg.creator_id))
                """).param("id", pingId).query(Long.class).single();
    }

    private long participantCount(UUID pingId, UUID userId) {
        if (userId == null) {
            return jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                    .param("id", pingId).query(Long.class).single();
        }
        return jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id AND user_id = :u")
                .param("id", pingId).param("u", userId).query(Long.class).single();
    }

    private record PingRow(String status, Instant expiresAt) {
    }

    private PingRow row(UUID pingId) {
        return jdbcClient.sql("SELECT status, expires_at FROM pings WHERE id = :id").param("id", pingId)
                .query((rs, n) -> new PingRow(rs.getString("status"),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant())).single();
    }

    private record ParticipantRow(UUID id, UUID friendshipId, String status, Instant joinedAt, Instant leftAt,
                                  Instant updatedAt) {
    }

    private ParticipantRow participant(UUID pingId, UUID userId) {
        return jdbcClient.sql("""
                SELECT id, friendship_id, status, joined_at, left_at, updated_at
                FROM ping_participants WHERE ping_id = :p AND user_id = :u
                """).param("p", pingId).param("u", userId)
                .query((rs, n) -> new ParticipantRow(rs.getObject("id", UUID.class),
                        rs.getObject("friendship_id", UUID.class), rs.getString("status"),
                        rs.getObject("joined_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("left_at", OffsetDateTime.class) == null ? null
                                : rs.getObject("left_at", OffsetDateTime.class).toInstant(),
                        rs.getObject("updated_at", OffsetDateTime.class).toInstant())).single();
    }

    private UUID user(String prefix) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(T0, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, display_name, created_at, updated_at, email_verified_at)
                VALUES (:id, :email, 'hash', :name, :ts, :ts, :ts)
                """).param("id", id).param("email", prefix + "-" + id + "@example.com")
                .param("name", prefix).param("ts", ts).update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username, created_at, updated_at)
                VALUES (:id, :u, :ts, :ts)
                """).param("id", id).param("u", ("u_" + prefix + "_" + id.toString().substring(0, 6)).toLowerCase())
                .param("ts", ts).update();
        createdUserIds.add(id);
        return id;
    }

    private UUID friendship(UUID x, UUID y, Instant createdAt, Instant endedAt) {
        UserPair pair = UserPair.of(x, y);
        UUID id = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO friendships (id, user_low_id, user_high_id, created_at, ended_at, ended_by, end_reason)
                VALUES (:id, :low, :high, :c, :e, :by, :r)
                """).param("id", id).param("low", pair.lowId()).param("high", pair.highId())
                .param("c", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .param("e", endedAt == null ? null : OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC))
                .param("by", endedAt == null ? null : x).param("r", endedAt == null ? null : "UNFRIENDED").update();
        return id;
    }

    private void endFriendship(UUID id, UUID endedBy, Instant endedAt) {
        jdbcClient.sql("UPDATE friendships SET ended_at = :e, ended_by = :by, end_reason = 'UNFRIENDED' WHERE id = :id")
                .param("e", OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC)).param("by", endedBy)
                .param("id", id).update();
    }

    private void insertBlock(UUID blocker, UUID blocked) {
        jdbcClient.sql("INSERT INTO user_blocks (blocker_id, blocked_id, created_at) VALUES (:a, :b, :ts)")
                .param("a", blocker).param("b", blocked)
                .param("ts", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC)).update();
    }
}
