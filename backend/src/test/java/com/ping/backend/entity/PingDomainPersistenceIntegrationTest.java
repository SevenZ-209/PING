package com.ping.backend.entity;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class PingDomainPersistenceIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant CREATED_AT =
            Instant.parse("2026-05-01T10:15:30.123456Z");

    private static final Instant EXPIRES_AT =
            CREATED_AT.plus(Duration.ofHours(3));

    private static final UUID USER_A =
            UUID.fromString("00000000-0000-0000-0000-000000000501");

    private static final UUID USER_B =
            UUID.fromString("00000000-0000-0000-0000-000000000502");

    private static final UUID USER_C =
            UUID.fromString("00000000-0000-0000-0000-000000000503");

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private JdbcClient jdbcClient;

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
    void persistenceInfrastructure_validatesV1ThroughV5Mappings() {
        assertThat(postgres.isRunning()).isTrue();
        assertThat(entityManager).isNotNull();

        List<String> versions = jdbcClient.sql("""
                SELECT version
                FROM flyway_schema_history
                WHERE success = TRUE
                  AND version IS NOT NULL
                ORDER BY installed_rank
                """)
                .query(String.class)
                .list();

        assertThat(versions).containsExactly("1", "2", "3", "4", "5");
    }

    @Test
    void ping_immediateEditAndCancel_roundTripsWithMicrosecondPrecisionAndImmutableFields() {
        createUser(USER_A);

        UUID pingId = UUID.randomUUID();
        Instant startsAt = CREATED_AT.plus(Duration.ofMinutes(20));
        Ping ping = Ping.create(
                pingId,
                USER_A,
                " \u00A0 Late Night Pho \u2003 ",
                PingCategory.FOOD,
                "  District 1 ",
                "Extra brisket",
                PingAudienceType.SELECTED_FRIENDS,
                startsAt,
                EXPIRES_AT,
                8,
                CREATED_AT
        );

        Ping reloadedAfterCreate = inTransaction(() -> {
            entityManager.persist(ping);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(Ping.class, pingId);
        });

        assertThat(reloadedAfterCreate.getId()).isEqualTo(pingId);
        assertThat(reloadedAfterCreate.getCreatorId()).isEqualTo(USER_A);
        assertThat(reloadedAfterCreate.getTitle()).isEqualTo("Late Night Pho");
        assertThat(reloadedAfterCreate.getCategory()).isEqualTo(PingCategory.FOOD);
        assertThat(reloadedAfterCreate.getLocationText()).isEqualTo("District 1");
        assertThat(reloadedAfterCreate.getNote()).isEqualTo("Extra brisket");
        assertThat(reloadedAfterCreate.getAudienceType())
                .isEqualTo(PingAudienceType.SELECTED_FRIENDS);
        assertThat(reloadedAfterCreate.getStartsAt()).isEqualTo(startsAt);
        assertThat(reloadedAfterCreate.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(reloadedAfterCreate.getMaxParticipants()).isEqualTo(8);
        assertThat(reloadedAfterCreate.getStatus()).isEqualTo(PingStatus.ACTIVE);
        assertThat(reloadedAfterCreate.getCancelledAt()).isNull();
        assertThat(reloadedAfterCreate.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(reloadedAfterCreate.getUpdatedAt()).isEqualTo(CREATED_AT);

        Instant editTime = CREATED_AT.plus(Duration.ofMinutes(5));
        Ping reloadedAfterEdit = inTransaction(() -> {
            Ping managed = entityManager.find(Ping.class, pingId);
            assertThat(managed.editDetails(" \u00A0 District 3 ", null, editTime))
                    .isTrue();
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(Ping.class, pingId);
        });

        assertThat(reloadedAfterEdit.getLocationText()).isEqualTo("District 3");
        assertThat(reloadedAfterEdit.getNote()).isNull();
        assertThat(reloadedAfterEdit.getUpdatedAt()).isEqualTo(editTime);

        Instant cancelTime = editTime.plus(Duration.ofMinutes(5));
        Ping reloadedAfterCancel = inTransaction(() -> {
            Ping managed = entityManager.find(Ping.class, pingId);
            assertThat(managed.cancel(cancelTime)).isTrue();
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(Ping.class, pingId);
        });

        assertThat(reloadedAfterCancel.getStatus()).isEqualTo(PingStatus.CANCELLED);
        assertThat(reloadedAfterCancel.getCancelledAt()).isEqualTo(cancelTime);
        assertThat(reloadedAfterCancel.getUpdatedAt()).isEqualTo(cancelTime);
        assertThat(reloadedAfterCancel.getTitle()).isEqualTo("Late Night Pho");
        assertThat(reloadedAfterCancel.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(reloadedAfterCancel.getCreatedAt()).isEqualTo(CREATED_AT);

        Map<String, Object> dbRow = jdbcClient.sql("""
                SELECT category, audience_type, status, location_text, note
                FROM pings
                WHERE id = :id
                """)
                .param("id", pingId)
                .query()
                .singleRow();
        assertThat(dbRow.get("category")).isEqualTo("FOOD");
        assertThat(dbRow.get("audience_type")).isEqualTo("SELECTED_FRIENDS");
        assertThat(dbRow.get("status")).isEqualTo("CANCELLED");
        assertThat(dbRow.get("location_text")).isEqualTo("District 3");
        assertThat(dbRow.get("note")).isNull();

        UUID nullablePingId = UUID.randomUUID();
        Ping immediateNullable = Ping.create(
                nullablePingId,
                USER_A,
                "Quick Hangout",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null,
                CREATED_AT
        );

        Ping reloadedImmediate = inTransaction(() -> {
            entityManager.persist(immediateNullable);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(Ping.class, nullablePingId);
        });

        assertThat(reloadedImmediate.getStartsAt()).isNull();
        assertThat(reloadedImmediate.getLocationText()).isNull();
        assertThat(reloadedImmediate.getNote()).isNull();
        assertThat(reloadedImmediate.getMaxParticipants()).isNull();
    }

    @Test
    void pingRecipient_roundTripsCompositeIdAndSurvivesFriendshipTermination() {
        createUser(USER_A);
        createUser(USER_B);
        createUser(USER_C);

        UUID friendshipAB = UUID.randomUUID();
        UUID friendshipAC = UUID.randomUUID();
        insertFriendship(friendshipAB, USER_A, USER_B, CREATED_AT);
        insertFriendship(friendshipAC, USER_A, USER_C, CREATED_AT);

        UUID pingId = UUID.randomUUID();
        Ping ping = Ping.create(
                pingId,
                USER_A,
                "Movie Night",
                PingCategory.MOVIES,
                null,
                null,
                PingAudienceType.SELECTED_FRIENDS,
                null,
                EXPIRES_AT,
                4,
                CREATED_AT
        );

        PingRecipient recipientB = PingRecipient.create(pingId, USER_B, friendshipAB, CREATED_AT);
        PingRecipient recipientC = PingRecipient.create(pingId, USER_C, friendshipAC, CREATED_AT);

        inTransactionVoid(() -> {
            entityManager.persist(ping);
            entityManager.persist(recipientB);
            entityManager.persist(recipientC);
            entityManager.flush();
            entityManager.clear();
        });

        jdbcClient.sql("""
                UPDATE friendships
                SET ended_at = :endedAt, ended_by = :endedBy, end_reason = 'UNFRIENDED'
                WHERE id = :id
                """)
                .param("id", friendshipAB)
                .param("endedAt", OffsetDateTime.ofInstant(CREATED_AT.plusSeconds(30), ZoneOffset.UTC))
                .param("endedBy", USER_A)
                .update();

        PingRecipient foundB = inTransaction(() ->
                entityManager.find(PingRecipient.class, new PingRecipientId(pingId, USER_B))
        );
        PingRecipient foundC = inTransaction(() ->
                entityManager.find(PingRecipient.class, new PingRecipientId(pingId, USER_C))
        );

        assertThat(foundB).isNotNull();
        assertThat(foundB.getId()).isEqualTo(new PingRecipientId(pingId, USER_B));
        assertThat(foundB.getFriendshipId()).isEqualTo(friendshipAB);
        assertThat(foundB.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(foundC).isNotNull();
        assertThat(foundC.getFriendshipId()).isEqualTo(friendshipAC);
    }

    @Test
    void pingParticipant_joinLeaveRejoinAndEndedFriendship_persistLatestStateCleanly() {
        createUser(USER_A);
        createUser(USER_B);

        UUID friendshipF1 = UUID.randomUUID();
        insertFriendship(friendshipF1, USER_A, USER_B, CREATED_AT);

        UUID pingId = UUID.randomUUID();
        Ping ping = Ping.create(
                pingId,
                USER_A,
                "Tennis",
                PingCategory.SPORTS,
                "Court 2",
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                4,
                CREATED_AT
        );

        UUID participantId = UUID.randomUUID();
        Instant joinTime = CREATED_AT.plusSeconds(15);
        PingParticipant participant = PingParticipant.join(
                participantId,
                pingId,
                USER_B,
                friendshipF1,
                joinTime
        );

        PingParticipant afterJoin = inTransaction(() -> {
            entityManager.persist(ping);
            entityManager.persist(participant);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(PingParticipant.class, participantId);
        });

        assertThat(afterJoin.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(afterJoin.getFriendshipId()).isEqualTo(friendshipF1);
        assertThat(afterJoin.getJoinedAt()).isEqualTo(joinTime);
        assertThat(afterJoin.getLeftAt()).isNull();

        Instant leaveTime = joinTime.plusSeconds(30);
        PingParticipant afterLeave = inTransaction(() -> {
            PingParticipant managed = entityManager.find(PingParticipant.class, participantId);
            assertThat(managed.leave(leaveTime)).isTrue();
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(PingParticipant.class, participantId);
        });

        assertThat(afterLeave.getStatus()).isEqualTo(PingParticipantStatus.LEFT);
        assertThat(afterLeave.getLeftAt()).isEqualTo(leaveTime);
        assertThat(afterLeave.getUpdatedAt()).isEqualTo(leaveTime);

        jdbcClient.sql("""
                UPDATE friendships
                SET ended_at = :endedAt, ended_by = :endedBy, end_reason = 'UNFRIENDED'
                WHERE id = :id
                """)
                .param("id", friendshipF1)
                .param("endedAt", OffsetDateTime.ofInstant(leaveTime.plusSeconds(10), ZoneOffset.UTC))
                .param("endedBy", USER_A)
                .update();

        UUID friendshipF2 = UUID.randomUUID();
        Instant f2CreatedAt = leaveTime.plusSeconds(20);
        insertFriendship(friendshipF2, USER_A, USER_B, f2CreatedAt);

        Instant rejoinTime = f2CreatedAt.plusSeconds(10);
        PingParticipant afterRejoin = inTransaction(() -> {
            PingParticipant managed = entityManager.find(PingParticipant.class, participantId);
            managed.rejoin(friendshipF2, rejoinTime);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(PingParticipant.class, participantId);
        });

        assertThat(afterRejoin.getId()).isEqualTo(participantId);
        assertThat(afterRejoin.getPingId()).isEqualTo(pingId);
        assertThat(afterRejoin.getUserId()).isEqualTo(USER_B);
        assertThat(afterRejoin.getFriendshipId()).isEqualTo(friendshipF2);
        assertThat(afterRejoin.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(afterRejoin.getJoinedAt()).isEqualTo(rejoinTime);
        assertThat(afterRejoin.getLeftAt()).isNull();
        assertThat(afterRejoin.getUpdatedAt()).isEqualTo(rejoinTime);

        Integer rowCount = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM ping_participants
                WHERE ping_id = :pingId AND user_id = :userId
                """)
                .param("pingId", pingId)
                .param("userId", USER_B)
                .query(Integer.class)
                .single();
        assertThat(rowCount).isEqualTo(1);
    }

    private void createUser(UUID userId) {
        OffsetDateTime ts = OffsetDateTime.ofInstant(CREATED_AT, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', 'Persistence User',
                     :createdAt, :updatedAt, :verifiedAt)
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("createdAt", ts)
                .param("updatedAt", ts)
                .param("verifiedAt", ts)
                .update();
        createdUserIds.add(userId);
    }

    private void insertFriendship(
            UUID friendshipId,
            UUID userLowId,
            UUID userHighId,
            Instant createdAt
    ) {
        OffsetDateTime ts = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO friendships
                    (id, user_low_id, user_high_id, created_at)
                VALUES
                    (:id, :lowId, :highId, :createdAt)
                """)
                .param("id", friendshipId)
                .param("lowId", userLowId)
                .param("highId", userHighId)
                .param("createdAt", ts)
                .update();
    }

    private <T> T inTransaction(Supplier<T> supplier) {
        return transactionTemplate.execute(status -> supplier.get());
    }

    private void inTransactionVoid(Runnable runnable) {
        transactionTemplate.executeWithoutResult(status -> runnable.run());
    }
}
