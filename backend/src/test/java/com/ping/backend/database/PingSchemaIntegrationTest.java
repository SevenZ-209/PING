package com.ping.backend.database;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class PingSchemaIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final OffsetDateTime BASE_TIME =
            OffsetDateTime.parse("2026-05-01T10:15:30.123456Z");

    private static final OffsetDateTime EXPIRES_AT =
            BASE_TIME.plusHours(2);

    private static final UUID USER_A =
            UUID.fromString("00000000-0000-0000-0000-000000000011");

    private static final UUID USER_B =
            UUID.fromString("00000000-0000-0000-0000-000000000012");

    private static final UUID USER_C =
            UUID.fromString("00000000-0000-0000-0000-000000000013");

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<UUID> createdUserIds = new ArrayList<>();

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
    void schema_appliesMigrationsOneThroughFiveAndContainsAllTwelveBusinessTables() {
        List<String> versions = jdbcClient.sql("""
                SELECT version
                FROM flyway_schema_history
                WHERE success = true
                  AND version IS NOT NULL
                ORDER BY installed_rank
                """)
                .query(String.class)
                .list();

        List<String> businessTables = jdbcClient.sql("""
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = 'public'
                  AND table_type = 'BASE TABLE'
                  AND table_name <> 'flyway_schema_history'
                ORDER BY table_name
                """)
                .query(String.class)
                .list();

        assertThat(versions).containsExactly("1", "2", "3", "4", "5");
        assertThat(businessTables).containsExactlyInAnyOrder(
                "users",
                "user_identities",
                "auth_sessions",
                "auth_refresh_tokens",
                "email_verification_tokens",
                "user_profiles",
                "friend_requests",
                "friendships",
                "user_blocks",
                "pings",
                "ping_recipients",
                "ping_participants"
        );
    }

    @Test
    void migrateFromV4ToV5_preservesExistingAccountsProfilesAndFriendships() {
        try (PostgreSQLContainer<?> database =
                     new PostgreSQLContainer<>("postgres:17")) {
            database.start();
            DataSource dataSource = dataSource(database);
            JdbcClient upgradeJdbc = JdbcClient.create(dataSource);

            flyway(dataSource, MigrationVersion.fromVersion("4")).migrate();

            UUID userLow = USER_A;
            UUID userHigh = USER_B;
            UUID friendshipId = UUID.randomUUID();
            OffsetDateTime createdAt = BASE_TIME;

            upgradeJdbc.sql("""
                    INSERT INTO users
                        (id, email, password_hash, display_name,
                         created_at, updated_at, email_verified_at)
                    VALUES
                        (:id, :email, 'hash', :displayName,
                         :createdAt, :updatedAt, :verifiedAt)
                    """)
                    .param("id", userLow)
                    .param("email", "low@example.com")
                    .param("displayName", "Low User")
                    .param("createdAt", createdAt)
                    .param("updatedAt", createdAt)
                    .param("verifiedAt", createdAt)
                    .update();

            upgradeJdbc.sql("""
                    INSERT INTO users
                        (id, email, password_hash, display_name,
                         created_at, updated_at, email_verified_at)
                    VALUES
                        (:id, :email, 'hash', :displayName,
                         :createdAt, :updatedAt, :verifiedAt)
                    """)
                    .param("id", userHigh)
                    .param("email", "high@example.com")
                    .param("displayName", "High User")
                    .param("createdAt", createdAt)
                    .param("updatedAt", createdAt)
                    .param("verifiedAt", createdAt)
                    .update();

            upgradeJdbc.sql("""
                    INSERT INTO user_profiles
                        (user_id, username, created_at, updated_at)
                    VALUES
                        (:userId, :username, :createdAt, :updatedAt)
                    """)
                    .param("userId", userLow)
                    .param("username", "low.user")
                    .param("createdAt", createdAt)
                    .param("updatedAt", createdAt)
                    .update();

            upgradeJdbc.sql("""
                    INSERT INTO friendships
                        (id, user_low_id, user_high_id, created_at)
                    VALUES
                        (:id, :low, :high, :createdAt)
                    """)
                    .param("id", friendshipId)
                    .param("low", userLow)
                    .param("high", userHigh)
                    .param("createdAt", createdAt)
                    .update();

            flyway(dataSource, null).migrate();

            List<String> versions = upgradeJdbc.sql("""
                    SELECT version
                    FROM flyway_schema_history
                    WHERE success = true
                      AND version IS NOT NULL
                    ORDER BY installed_rank
                    """)
                    .query(String.class)
                    .list();

            Integer activeFriendshipCount = upgradeJdbc.sql("""
                    SELECT COUNT(*)
                    FROM friendships
                    WHERE id = :id
                      AND user_low_id = :low
                      AND user_high_id = :high
                      AND ended_at IS NULL
                    """)
                    .param("id", friendshipId)
                    .param("low", userLow)
                    .param("high", userHigh)
                    .query(Integer.class)
                    .single();

            Integer profileCount = upgradeJdbc.sql("""
                    SELECT COUNT(*)
                    FROM user_profiles
                    WHERE user_id = :userId AND username = 'low.user'
                    """)
                    .param("userId", userLow)
                    .query(Integer.class)
                    .single();

            assertThat(versions).containsExactly("1", "2", "3", "4", "5");
            assertThat(activeFriendshipCount).isEqualTo(1);
            assertThat(profileCount).isEqualTo(1);
            assertThat(upgradeJdbc.sql("SELECT COUNT(*) FROM pings")
                    .query(Integer.class).single()).isZero();
            assertThat(upgradeJdbc.sql("SELECT COUNT(*) FROM ping_recipients")
                    .query(Integer.class).single()).isZero();
            assertThat(upgradeJdbc.sql("SELECT COUNT(*) FROM ping_participants")
                    .query(Integer.class).single()).isZero();
        }
    }

    @Test
    void schema_containsRequiredColumnsTypesDefaultsAndNullability() {
        List<ColumnMetadata> columns = jdbcClient.sql("""
                SELECT table_name,
                       column_name,
                       data_type,
                       character_maximum_length,
                       is_nullable,
                       column_default
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name IN ('pings', 'ping_recipients', 'ping_participants')
                ORDER BY table_name, ordinal_position
                """)
                .query((row, rowNum) -> new ColumnMetadata(
                        row.getString("table_name"),
                        row.getString("column_name"),
                        row.getString("data_type"),
                        (Integer) row.getObject("character_maximum_length"),
                        row.getString("is_nullable"),
                        row.getString("column_default")
                ))
                .list();

        assertThat(columns).containsExactly(
                new ColumnMetadata("ping_participants", "id", "uuid", null, "NO", null),
                new ColumnMetadata("ping_participants", "ping_id", "uuid", null, "NO", null),
                new ColumnMetadata("ping_participants", "user_id", "uuid", null, "NO", null),
                new ColumnMetadata("ping_participants", "friendship_id", "uuid", null, "NO", null),
                new ColumnMetadata("ping_participants", "status", "character varying", 20, "NO", null),
                new ColumnMetadata("ping_participants", "joined_at", "timestamp with time zone", null, "NO", null),
                new ColumnMetadata("ping_participants", "left_at", "timestamp with time zone", null, "YES", null),
                new ColumnMetadata("ping_participants", "updated_at", "timestamp with time zone", null, "NO", null),
                new ColumnMetadata("ping_recipients", "ping_id", "uuid", null, "NO", null),
                new ColumnMetadata("ping_recipients", "recipient_id", "uuid", null, "NO", null),
                new ColumnMetadata("ping_recipients", "friendship_id", "uuid", null, "NO", null),
                new ColumnMetadata("ping_recipients", "created_at", "timestamp with time zone", null, "NO", "CURRENT_TIMESTAMP"),
                new ColumnMetadata("pings", "id", "uuid", null, "NO", null),
                new ColumnMetadata("pings", "creator_id", "uuid", null, "NO", null),
                new ColumnMetadata("pings", "title", "character varying", 80, "NO", null),
                new ColumnMetadata("pings", "category", "character varying", 30, "NO", null),
                new ColumnMetadata("pings", "location_text", "character varying", 100, "YES", null),
                new ColumnMetadata("pings", "note", "character varying", 200, "YES", null),
                new ColumnMetadata("pings", "audience_type", "character varying", 20, "NO", null),
                new ColumnMetadata("pings", "starts_at", "timestamp with time zone", null, "YES", null),
                new ColumnMetadata("pings", "expires_at", "timestamp with time zone", null, "NO", null),
                new ColumnMetadata("pings", "max_participants", "integer", null, "YES", null),
                new ColumnMetadata("pings", "status", "character varying", 20, "NO", null),
                new ColumnMetadata("pings", "cancelled_at", "timestamp with time zone", null, "YES", null),
                new ColumnMetadata("pings", "created_at", "timestamp with time zone", null, "NO", "CURRENT_TIMESTAMP"),
                new ColumnMetadata("pings", "updated_at", "timestamp with time zone", null, "NO", "CURRENT_TIMESTAMP")
        );
    }

    @Test
    void schema_containsRequiredNamedConstraintsForeignKeysAndCascades() {
        List<String> constraintNames = jdbcClient.sql("""
                SELECT constraint_name
                FROM information_schema.table_constraints
                WHERE table_schema = 'public'
                  AND table_name IN ('pings', 'ping_recipients', 'ping_participants')
                """)
                .query(String.class)
                .list();

        assertThat(constraintNames).contains(
                "pk_pings",
                "fk_pings_creator",
                "chk_pings_title_nonblank",
                "chk_pings_category",
                "chk_pings_location_nonblank",
                "chk_pings_note_nonblank",
                "chk_pings_audience_type",
                "chk_pings_schedule_bounds",
                "chk_pings_lifetime_bounds",
                "chk_pings_max_participants",
                "chk_pings_status",
                "chk_pings_cancellation_state",
                "chk_pings_timestamps",
                "pk_ping_recipients",
                "fk_ping_recipients_ping",
                "fk_ping_recipients_recipient",
                "fk_ping_recipients_friendship",
                "pk_ping_participants",
                "fk_ping_participants_ping",
                "fk_ping_participants_user",
                "fk_ping_participants_friendship",
                "uq_ping_participants_ping_user",
                "chk_ping_participants_status",
                "chk_ping_participants_leave_state",
                "chk_ping_participants_timestamps"
        );

        List<String> nonCascadeForeignKeys = jdbcClient.sql("""
                SELECT constraint_name
                FROM information_schema.referential_constraints
                WHERE constraint_schema = 'public'
                  AND constraint_name IN (
                      'fk_pings_creator',
                      'fk_ping_recipients_ping',
                      'fk_ping_recipients_recipient',
                      'fk_ping_recipients_friendship',
                      'fk_ping_participants_ping',
                      'fk_ping_participants_user',
                      'fk_ping_participants_friendship'
                  )
                  AND delete_rule <> 'CASCADE'
                """)
                .query(String.class)
                .list();

        assertThat(nonCascadeForeignKeys).isEmpty();

        String pingStatusCheck = jdbcClient.sql("""
                SELECT pg_get_constraintdef(oid)
                FROM pg_constraint
                WHERE conname = 'chk_pings_status'
                """)
                .query(String.class)
                .single();
        assertThat(pingStatusCheck).contains("ACTIVE", "CANCELLED");

        String participantStatusCheck = jdbcClient.sql("""
                SELECT pg_get_constraintdef(oid)
                FROM pg_constraint
                WHERE conname = 'chk_ping_participants_status'
                """)
                .query(String.class)
                .single();
        assertThat(participantStatusCheck).contains("JOINED", "LEFT");
    }

    @Test
    void schema_containsExactIndexesOrderingAndPartialPredicates() {
        List<String> indexes = jdbcClient.sql("""
                SELECT indexname
                FROM pg_indexes
                WHERE schemaname = 'public'
                  AND tablename IN ('pings', 'ping_recipients', 'ping_participants')
                """)
                .query(String.class)
                .list();

        assertThat(indexes).containsExactlyInAnyOrder(
                "pk_pings",
                "idx_pings_active_feed",
                "idx_pings_creator_created",
                "idx_pings_active_expires",
                "pk_ping_recipients",
                "idx_ping_recipients_recipient",
                "idx_ping_recipients_friendship",
                "pk_ping_participants",
                "uq_ping_participants_ping_user",
                "idx_ping_participants_joined",
                "idx_ping_participants_user",
                "idx_ping_participants_friendship"
        );

        assertIndexDefinitionContains("idx_pings_active_feed", "(created_at DESC, id)", "ACTIVE");
        assertIndexDefinitionContains("idx_pings_creator_created", "(creator_id, created_at DESC, id)", null);
        assertIndexDefinitionContains("idx_pings_active_expires", "(expires_at)", "ACTIVE");
        assertIndexDefinitionContains("idx_ping_recipients_recipient", "(recipient_id, ping_id)", null);
        assertIndexDefinitionContains("idx_ping_recipients_friendship", "(friendship_id)", null);
        assertIndexDefinitionContains("idx_ping_participants_joined", "(ping_id, joined_at, user_id)", "JOINED");
        assertIndexDefinitionContains("idx_ping_participants_user", "(user_id, ping_id)", null);
        assertIndexDefinitionContains("idx_ping_participants_friendship", "(friendship_id)", null);
    }

    @Test
    void insertPing_validBoundariesAndDefaults_succeedsWithMicrosecondRoundTrip() {
        UUID creator = createUser(USER_A);

        UUID defaultTimestampsPing = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, location_text, note,
                     audience_type, starts_at, expires_at, max_participants, status)
                VALUES
                    (:id, :creatorId, :title, :category, NULL, NULL,
                     :audience, NULL, CURRENT_TIMESTAMP + INTERVAL '1 hour', NULL, 'ACTIVE')
                """)
                .param("id", defaultTimestampsPing)
                .param("creatorId", creator)
                .param("title", "Default Time Ping")
                .param("category", "OTHER")
                .param("audience", "ALL_FRIENDS")
                .update();

        Map<String, Object> defaultRow = jdbcClient.sql("""
                SELECT created_at, updated_at
                FROM pings
                WHERE id = :id
                """)
                .param("id", defaultTimestampsPing)
                .query()
                .singleRow();
        assertThat(defaultRow.get("created_at")).isNotNull();
        assertThat(defaultRow.get("updated_at")).isNotNull();

        insertPing(
                UUID.randomUUID(),
                creator,
                "Scheduled Cap 2 Min Lifetime",
                "COFFEE",
                "Saigon Café",
                "Bring laptop",
                "ALL_FRIENDS",
                BASE_TIME.minusSeconds(60),
                BASE_TIME.plusMinutes(15),
                2,
                "ACTIVE",
                null,
                BASE_TIME,
                BASE_TIME
        );

        UUID scheduledId = UUID.randomUUID();
        OffsetDateTime maxExpiry = BASE_TIME.plusHours(24);
        insertPing(
                scheduledId,
                creator,
                "Exact 24h Max Capacity 50",
                "HANGOUT",
                "a".repeat(100),
                "b".repeat(200),
                "SELECTED_FRIENDS",
                maxExpiry,
                maxExpiry,
                50,
                "CANCELLED",
                BASE_TIME,
                BASE_TIME,
                BASE_TIME.plusSeconds(10)
        );

        OffsetDateTime storedExpiresAt = jdbcClient.sql("""
                SELECT expires_at
                FROM pings
                WHERE id = :id
                """)
                .param("id", scheduledId)
                .query(OffsetDateTime.class)
                .single();

        assertThat(storedExpiresAt.toInstant()).isEqualTo(maxExpiry.toInstant());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "COFFEE",
            "FOOD",
            "STUDY",
            "MOVIES",
            "GAMING",
            "SPORTS",
            "HANGOUT",
            "OTHER"
    })
    void insertPing_allApprovedCategories_succeed(String category) {
        UUID creator = createUser();
        insertPing(
                UUID.randomUUID(),
                creator,
                "Category Ping",
                category,
                null,
                null,
                "ALL_FRIENDS",
                null,
                EXPIRES_AT,
                null,
                "ACTIVE",
                null,
                BASE_TIME,
                BASE_TIME
        );
    }

    @ParameterizedTest(name = "invalid field {0} violates 23514/{1}")
    @MethodSource("invalidPingConstraintCases")
    void insertPing_checkConstraintViolations_rejectWithExpectedConstraint(
            String caseName,
            String title,
            String category,
            String locationText,
            String note,
            String audienceType,
            OffsetDateTime startsAt,
            OffsetDateTime expiresAt,
            Integer maxParticipants,
            String status,
            OffsetDateTime cancelledAt,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            String expectedConstraint
    ) {
        UUID creator = createUser();

        assertConstraintViolation(
                () -> insertPing(
                        UUID.randomUUID(),
                        creator,
                        title,
                        category,
                        locationText,
                        note,
                        audienceType,
                        startsAt,
                        expiresAt,
                        maxParticipants,
                        status,
                        cancelledAt,
                        createdAt,
                        updatedAt
                ),
                "23514",
                expectedConstraint
        );
    }

    @ParameterizedTest(name = "overlong {0} violates 22001")
    @CsvSource({
            "title,81,COFFEE",
            "location,101,COFFEE",
            "note,201,COFFEE"
    })
    void insertPing_overlongStrings_rejectWithStringTruncation(
            String target,
            int length,
            String category
    ) {
        UUID creator = createUser();
        String title = "title".equals(target) ? "t".repeat(length) : "Valid";
        String location = "location".equals(target) ? "l".repeat(length) : null;
        String note = "note".equals(target) ? "n".repeat(length) : null;

        assertSqlState(
                () -> insertPing(
                        UUID.randomUUID(),
                        creator,
                        title,
                        category,
                        location,
                        note,
                        "ALL_FRIENDS",
                        null,
                        EXPIRES_AT,
                        null,
                        "ACTIVE",
                        null,
                        BASE_TIME,
                        BASE_TIME
                ),
                "22001"
        );
    }

    @Test
    void insertPing_missingRequiredColumnsAndInvalidCreatorFk_rejectWithExactSqlStates() {
        UUID creator = createUser();

        assertConstraintViolation(
                () -> insertPing(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "Orphan Ping",
                        "FOOD",
                        null,
                        null,
                        "ALL_FRIENDS",
                        null,
                        EXPIRES_AT,
                        null,
                        "ACTIVE",
                        null,
                        BASE_TIME,
                        BASE_TIME
                ),
                "23503",
                "fk_pings_creator"
        );

        assertNotNullViolation("pings", "id", () -> jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, audience_type, expires_at, status)
                VALUES
                    (NULL, :creatorId, 'No Id', 'FOOD', 'ALL_FRIENDS', :expiresAt, 'ACTIVE')
                """)
                .param("creatorId", creator)
                .param("expiresAt", EXPIRES_AT)
                .update());

        assertNotNullViolation("pings", "creator_id", () -> jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, audience_type, expires_at, status)
                VALUES
                    (:id, NULL, 'No Creator', 'FOOD', 'ALL_FRIENDS', :expiresAt, 'ACTIVE')
                """)
                .param("id", UUID.randomUUID())
                .param("expiresAt", EXPIRES_AT)
                .update());

        assertNotNullViolation("pings", "title", () -> jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, audience_type, expires_at, status)
                VALUES
                    (:id, :creatorId, NULL, 'FOOD', 'ALL_FRIENDS', :expiresAt, 'ACTIVE')
                """)
                .param("id", UUID.randomUUID())
                .param("creatorId", creator)
                .param("expiresAt", EXPIRES_AT)
                .update());

        assertNotNullViolation("pings", "category", () -> jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, audience_type, expires_at, status)
                VALUES
                    (:id, :creatorId, 'Valid', NULL, 'ALL_FRIENDS', :expiresAt, 'ACTIVE')
                """)
                .param("id", UUID.randomUUID())
                .param("creatorId", creator)
                .param("expiresAt", EXPIRES_AT)
                .update());

        assertNotNullViolation("pings", "audience_type", () -> jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, audience_type, expires_at, status)
                VALUES
                    (:id, :creatorId, 'Valid', 'FOOD', NULL, :expiresAt, 'ACTIVE')
                """)
                .param("id", UUID.randomUUID())
                .param("creatorId", creator)
                .param("expiresAt", EXPIRES_AT)
                .update());

        assertNotNullViolation("pings", "expires_at", () -> jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, audience_type, expires_at, status)
                VALUES
                    (:id, :creatorId, 'Valid', 'FOOD', 'ALL_FRIENDS', NULL, 'ACTIVE')
                """)
                .param("id", UUID.randomUUID())
                .param("creatorId", creator)
                .update());

        assertNotNullViolation("pings", "status", () -> jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, audience_type, expires_at, status)
                VALUES
                    (:id, :creatorId, 'Valid', 'FOOD', 'ALL_FRIENDS', :expiresAt, NULL)
                """)
                .param("id", UUID.randomUUID())
                .param("creatorId", creator)
                .param("expiresAt", EXPIRES_AT)
                .update());
    }

    @Test
    void pingsLifetimeConstraint_usesElapsedHoursAcrossDstTransition() {
        UUID creator = createUser();
        OffsetDateTime fallBackStart =
                OffsetDateTime.parse("2026-11-01T00:30:00-04:00");
        OffsetDateTime elapsed24Hours = fallBackStart.plusHours(24);
        OffsetDateTime calendarNextDay25ElapsedHours =
                OffsetDateTime.parse("2026-11-02T00:30:00-05:00");

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.executeWithoutResult(status -> {
            jdbcClient.sql("SET LOCAL TIME ZONE 'America/New_York'").update();

            insertPing(
                    UUID.randomUUID(),
                    creator,
                    "DST 24 Elapsed Hours",
                    "COFFEE",
                    null,
                    null,
                    "ALL_FRIENDS",
                    null,
                    elapsed24Hours,
                    null,
                    "ACTIVE",
                    null,
                    fallBackStart,
                    fallBackStart
            );
        });

        assertConstraintViolation(() -> template.executeWithoutResult(status -> {
            jdbcClient.sql("SET LOCAL TIME ZONE 'America/New_York'").update();
            insertPing(
                    UUID.randomUUID(),
                    creator,
                    "DST Calendar 25 Elapsed Hours",
                    "COFFEE",
                    null,
                    null,
                    "ALL_FRIENDS",
                    null,
                    calendarNextDay25ElapsedHours,
                    null,
                    "ACTIVE",
                    null,
                    fallBackStart,
                    fallBackStart
            );
        }), "23514", "chk_pings_lifetime_bounds");

        assertThat(jdbcClient.sql("SHOW TIME ZONE").query(String.class).single())
                .doesNotContain("America/New_York");
    }

    @Test
    void pingRecipients_enforcesKeysCascadesAndAllowsEndedFriendshipAndServiceBoundaries() {
        UUID creator = createUser(USER_A);
        UUID friendB = createUser(USER_B);
        UUID friendC = createUser(USER_C);
        UUID endedFriendship = UUID.randomUUID();
        UUID activeFriendship = UUID.randomUUID();
        insertFriendship(
                endedFriendship,
                USER_A,
                USER_B,
                BASE_TIME,
                BASE_TIME.plusMinutes(10),
                USER_A,
                "UNFRIENDED"
        );
        insertFriendship(activeFriendship, USER_A, USER_C, BASE_TIME, null, null, null);

        UUID pingId = UUID.randomUUID();
        insertPing(
                pingId,
                creator,
                "Selected Hangout",
                "HANGOUT",
                null,
                null,
                "ALL_FRIENDS",
                null,
                EXPIRES_AT,
                null,
                "ACTIVE",
                null,
                BASE_TIME,
                BASE_TIME
        );

        jdbcClient.sql("""
                INSERT INTO ping_recipients (ping_id, recipient_id, friendship_id)
                VALUES (:pingId, :recipientId, :friendshipId)
                """)
                .param("pingId", pingId)
                .param("recipientId", friendB)
                .param("friendshipId", endedFriendship)
                .update();

        jdbcClient.sql("""
                INSERT INTO ping_recipients
                    (ping_id, recipient_id, friendship_id, created_at)
                VALUES
                    (:pingId, :recipientId, :friendshipId, :createdAt)
                """)
                .param("pingId", pingId)
                .param("recipientId", friendC)
                .param("friendshipId", activeFriendship)
                .param("createdAt", BASE_TIME)
                .update();

        Instant defaultCreatedAt = jdbcClient.sql("""
                SELECT created_at
                FROM ping_recipients
                WHERE ping_id = :pingId AND recipient_id = :recipientId
                """)
                .param("pingId", pingId)
                .param("recipientId", friendB)
                .query(Instant.class)
                .single();
        assertThat(defaultCreatedAt).isNotNull();

        assertConstraintViolation(
                () -> insertRecipient(pingId, friendC, activeFriendship),
                "23505",
                "pk_ping_recipients"
        );

        assertConstraintViolation(
                () -> insertRecipient(UUID.randomUUID(), friendC, activeFriendship),
                "23503",
                "fk_ping_recipients_ping"
        );

        assertConstraintViolation(
                () -> insertRecipient(pingId, UUID.randomUUID(), activeFriendship),
                "23503",
                "fk_ping_recipients_recipient"
        );

        assertConstraintViolation(
                () -> insertRecipient(pingId, creator, UUID.randomUUID()),
                "23503",
                "fk_ping_recipients_friendship"
        );

        assertNotNullViolation("ping_recipients", "friendship_id", () -> jdbcClient.sql("""
                INSERT INTO ping_recipients (ping_id, recipient_id, friendship_id)
                VALUES (:pingId, :recipientId, NULL)
                """)
                .param("pingId", pingId)
                .param("recipientId", creator)
                .update());
    }

    @Test
    void pingParticipants_validInvalidAndEndedFriendshipBehavior() {
        UUID creator = createUser(USER_A);
        UUID friendB = createUser(USER_B);
        UUID friendC = createUser(USER_C);
        UUID friendshipAB = UUID.randomUUID();
        UUID friendshipAC = UUID.randomUUID();
        insertFriendship(friendshipAB, USER_A, USER_B, BASE_TIME, null, null, null);
        insertFriendship(friendshipAC, USER_A, USER_C, BASE_TIME, null, null, null);

        UUID pingId = UUID.randomUUID();
        insertPing(
                pingId,
                creator,
                "Board Games",
                "GAMING",
                null,
                null,
                "ALL_FRIENDS",
                null,
                EXPIRES_AT,
                4,
                "ACTIVE",
                null,
                BASE_TIME,
                BASE_TIME
        );

        UUID joinedRowId = UUID.randomUUID();
        insertParticipant(
                joinedRowId,
                pingId,
                friendB,
                friendshipAB,
                "JOINED",
                BASE_TIME.plusMinutes(1),
                null,
                BASE_TIME.plusMinutes(1)
        );

        UUID leftRowId = UUID.randomUUID();
        insertParticipant(
                leftRowId,
                pingId,
                friendC,
                friendshipAC,
                "LEFT",
                BASE_TIME.plusMinutes(2),
                BASE_TIME.plusMinutes(2),
                BASE_TIME.plusMinutes(2)
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        friendB,
                        friendshipAB,
                        "JOINED",
                        BASE_TIME.plusMinutes(3),
                        null,
                        BASE_TIME.plusMinutes(3)
                ),
                "23505",
                "uq_ping_participants_ping_user"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        joinedRowId,
                        pingId,
                        createUser(),
                        friendshipAC,
                        "JOINED",
                        BASE_TIME,
                        null,
                        BASE_TIME
                ),
                "23505",
                "pk_ping_participants"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        friendB,
                        friendshipAB,
                        "JOINED",
                        BASE_TIME,
                        null,
                        BASE_TIME
                ),
                "23503",
                "fk_ping_participants_ping"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        UUID.randomUUID(),
                        friendshipAB,
                        "JOINED",
                        BASE_TIME,
                        null,
                        BASE_TIME
                ),
                "23503",
                "fk_ping_participants_user"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        createUser(),
                        UUID.randomUUID(),
                        "JOINED",
                        BASE_TIME,
                        null,
                        BASE_TIME
                ),
                "23503",
                "fk_ping_participants_friendship"
        );

        UUID stranger = createUser();
        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        stranger,
                        friendshipAB,
                        "PENDING",
                        BASE_TIME,
                        null,
                        BASE_TIME
                ),
                "23514",
                "chk_ping_participants_leave_state"
        );

        assertNotNullViolation("ping_participants", "status", () -> jdbcClient.sql("""
                INSERT INTO ping_participants
                    (id, ping_id, user_id, friendship_id, status, joined_at, left_at, updated_at)
                VALUES
                    (:id, :pingId, :userId, :friendshipId, NULL, :ts, NULL, :ts)
                """)
                .param("id", UUID.randomUUID())
                .param("pingId", pingId)
                .param("userId", stranger)
                .param("friendshipId", friendshipAB)
                .param("ts", BASE_TIME)
                .update());

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        stranger,
                        friendshipAB,
                        "JOINED",
                        BASE_TIME,
                        BASE_TIME,
                        BASE_TIME
                ),
                "23514",
                "chk_ping_participants_leave_state"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        stranger,
                        friendshipAB,
                        "LEFT",
                        BASE_TIME,
                        null,
                        BASE_TIME
                ),
                "23514",
                "chk_ping_participants_leave_state"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        stranger,
                        friendshipAB,
                        "LEFT",
                        BASE_TIME.plusMinutes(5),
                        BASE_TIME.plusMinutes(4),
                        BASE_TIME.plusMinutes(5)
                ),
                "23514",
                "chk_ping_participants_leave_state"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        stranger,
                        friendshipAB,
                        "LEFT",
                        BASE_TIME,
                        BASE_TIME.plusMinutes(5),
                        BASE_TIME.plusMinutes(4)
                ),
                "23514",
                "chk_ping_participants_leave_state"
        );

        assertConstraintViolation(
                () -> insertParticipant(
                        UUID.randomUUID(),
                        pingId,
                        stranger,
                        friendshipAB,
                        "JOINED",
                        BASE_TIME.plusMinutes(5),
                        null,
                        BASE_TIME.plusMinutes(4)
                ),
                "23514",
                "chk_ping_participants_timestamps"
        );

        jdbcClient.sql("""
                UPDATE friendships
                SET ended_at = :endedAt, ended_by = :endedBy, end_reason = 'UNFRIENDED'
                WHERE id = :id
                """)
                .param("id", friendshipAB)
                .param("endedAt", BASE_TIME.plusMinutes(10))
                .param("endedBy", USER_A)
                .update();

        Integer remainingRowCount = jdbcClient.sql("""
                SELECT COUNT(*) FROM ping_participants WHERE id = :id
                """)
                .param("id", joinedRowId)
                .query(Integer.class)
                .single();
        assertThat(remainingRowCount).isEqualTo(1);
    }

    @Test
    void cascades_deleteDependentRowsWhileIsolatingUnrelatedRecordsAndEndedFriendships() {
        UUID userA = createUser(USER_A);
        UUID userB = createUser(USER_B);
        UUID userC = createUser(USER_C);
        UUID userD = createUser();

        UUID friendshipAB = UUID.randomUUID();
        UUID friendshipAC = UUID.randomUUID();
        insertFriendship(friendshipAB, USER_A, USER_B, BASE_TIME, null, null, null);
        insertFriendship(friendshipAC, USER_A, USER_C, BASE_TIME, null, null, null);

        UUID ping1 = UUID.randomUUID();
        UUID ping2 = UUID.randomUUID();
        insertPing(ping1, userA, "Ping One", "FOOD", null, null, "SELECTED_FRIENDS",
                null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME);
        insertPing(ping2, userD, "Unrelated Ping", "STUDY", null, null, "ALL_FRIENDS",
                null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME);

        insertRecipient(ping1, userB, friendshipAB);
        insertRecipient(ping1, userC, friendshipAC);
        insertParticipant(UUID.randomUUID(), ping1, userB, friendshipAB, "JOINED",
                BASE_TIME, null, BASE_TIME);
        insertParticipant(UUID.randomUUID(), ping1, userC, friendshipAC, "JOINED",
                BASE_TIME, null, BASE_TIME);

        jdbcClient.sql("DELETE FROM users WHERE id = :id").param("id", userB).update();
        createdUserIds.remove(userB);

        assertThat(rowCount("ping_recipients", "ping_id", ping1)).isEqualTo(1);
        assertThat(rowCount("ping_participants", "ping_id", ping1)).isEqualTo(1);
        assertThat(rowCount("pings", "id", ping1)).isEqualTo(1);

        jdbcClient.sql("DELETE FROM friendships WHERE id = :id").param("id", friendshipAC).update();
        assertThat(rowCount("ping_recipients", "ping_id", ping1)).isZero();
        assertThat(rowCount("ping_participants", "ping_id", ping1)).isZero();
        assertThat(rowCount("pings", "id", ping1)).isEqualTo(1);

        insertFriendship(friendshipAC, USER_A, USER_C, BASE_TIME, null, null, null);
        insertRecipient(ping1, userC, friendshipAC);
        insertParticipant(UUID.randomUUID(), ping1, userC, friendshipAC, "JOINED",
                BASE_TIME, null, BASE_TIME);

        jdbcClient.sql("DELETE FROM pings WHERE id = :id").param("id", ping1).update();
        assertThat(rowCount("ping_recipients", "ping_id", ping1)).isZero();
        assertThat(rowCount("ping_participants", "ping_id", ping1)).isZero();
        assertThat(rowCount("users", "id", userA)).isEqualTo(1);
        assertThat(rowCount("friendships", "id", friendshipAC)).isEqualTo(1);
        assertThat(rowCount("pings", "id", ping2)).isEqualTo(1);

        insertPing(ping1, userA, "Cascade Creator Ping", "FOOD", null, null, "ALL_FRIENDS",
                null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME);
        insertParticipant(UUID.randomUUID(), ping1, userC, friendshipAC, "JOINED",
                BASE_TIME, null, BASE_TIME);

        jdbcClient.sql("DELETE FROM users WHERE id = :id").param("id", userA).update();
        createdUserIds.remove(userA);

        assertThat(rowCount("pings", "id", ping1)).isZero();
        assertThat(rowCount("ping_participants", "ping_id", ping1)).isZero();
        assertThat(rowCount("pings", "id", ping2)).isEqualTo(1);
        assertThat(rowCount("users", "id", userC)).isEqualTo(1);
    }

    private static Stream<Arguments> invalidPingConstraintCases() {
        return Stream.of(
                Arguments.of("empty title", "", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_title_nonblank"),
                Arguments.of("whitespace-only title", "   \t\n ", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_title_nonblank"),
                Arguments.of("invalid category", "Title", "PARTIES", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_category"),
                Arguments.of("empty location", "Title", "COFFEE", "", null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_location_nonblank"),
                Arguments.of("blank location", "Title", "COFFEE", "  \t ", null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_location_nonblank"),
                Arguments.of("empty note", "Title", "COFFEE", null, "", "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_note_nonblank"),
                Arguments.of("blank note", "Title", "COFFEE", null, " \r\n ", "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_note_nonblank"),
                Arguments.of("invalid audience", "Title", "COFFEE", null, null, "PUBLIC",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_audience_type"),
                Arguments.of("lifetime below 15m", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, BASE_TIME.plusMinutes(15).minusNanos(1000), null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_lifetime_bounds"),
                Arguments.of("lifetime above 24h", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, BASE_TIME.plusHours(24).plusNanos(1000), null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_lifetime_bounds"),
                Arguments.of("starts_at below -60s", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        BASE_TIME.minusSeconds(60).minusNanos(1000), EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_schedule_bounds"),
                Arguments.of("starts_at above expires_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        EXPIRES_AT.plusNanos(1000), EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_schedule_bounds"),
                Arguments.of("capacity 1", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, 1, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_max_participants"),
                Arguments.of("capacity 51", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, 51, "ACTIVE", null, BASE_TIME, BASE_TIME,
                        "chk_pings_max_participants"),
                Arguments.of("persisted EXPIRED status", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "EXPIRED", null, BASE_TIME, BASE_TIME,
                        "chk_pings_cancellation_state"),
                Arguments.of("ACTIVE with cancelled_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", BASE_TIME, BASE_TIME, BASE_TIME,
                        "chk_pings_cancellation_state"),
                Arguments.of("CANCELLED without cancelled_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "CANCELLED", null, BASE_TIME, BASE_TIME,
                        "chk_pings_cancellation_state"),
                Arguments.of("cancelled_at before created_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "CANCELLED", BASE_TIME.minusSeconds(1), BASE_TIME, BASE_TIME,
                        "chk_pings_cancellation_state"),
                Arguments.of("cancelled_at equals expires_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "CANCELLED", EXPIRES_AT, BASE_TIME, EXPIRES_AT,
                        "chk_pings_cancellation_state"),
                Arguments.of("cancelled_at after expires_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "CANCELLED", EXPIRES_AT.plusSeconds(1), BASE_TIME, EXPIRES_AT.plusSeconds(1),
                        "chk_pings_cancellation_state"),
                Arguments.of("cancelled_at after updated_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "CANCELLED", BASE_TIME.plusMinutes(5), BASE_TIME, BASE_TIME.plusMinutes(4),
                        "chk_pings_cancellation_state"),
                Arguments.of("updated_at before created_at", "Title", "COFFEE", null, null, "ALL_FRIENDS",
                        null, EXPIRES_AT, null, "ACTIVE", null, BASE_TIME, BASE_TIME.minusSeconds(1),
                        "chk_pings_timestamps")
        );
    }

    private UUID createUser() {
        return createUser(UUID.randomUUID());
    }

    private UUID createUser(UUID userId) {
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', 'Schema Test User',
                     :createdAt, :updatedAt, :verifiedAt)
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("createdAt", BASE_TIME)
                .param("updatedAt", BASE_TIME)
                .param("verifiedAt", BASE_TIME)
                .update();
        createdUserIds.add(userId);
        return userId;
    }

    private void insertFriendship(
            UUID id,
            UUID userLowId,
            UUID userHighId,
            OffsetDateTime createdAt,
            OffsetDateTime endedAt,
            UUID endedBy,
            String endReason
    ) {
        jdbcClient.sql("""
                INSERT INTO friendships
                    (id, user_low_id, user_high_id,
                     created_at, ended_at, ended_by, end_reason)
                VALUES
                    (:id, :userLowId, :userHighId,
                     :createdAt, :endedAt, :endedBy, :endReason)
                """)
                .param("id", id)
                .param("userLowId", userLowId)
                .param("userHighId", userHighId)
                .param("createdAt", createdAt)
                .param("endedAt", endedAt)
                .param("endedBy", endedBy)
                .param("endReason", endReason)
                .update();
    }

    private void insertPing(
            UUID id,
            UUID creatorId,
            String title,
            String category,
            String locationText,
            String note,
            String audienceType,
            OffsetDateTime startsAt,
            OffsetDateTime expiresAt,
            Integer maxParticipants,
            String status,
            OffsetDateTime cancelledAt,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
        jdbcClient.sql("""
                INSERT INTO pings
                    (id, creator_id, title, category, location_text, note,
                     audience_type, starts_at, expires_at, max_participants,
                     status, cancelled_at, created_at, updated_at)
                VALUES
                    (:id, :creatorId, :title, :category, :locationText, :note,
                     :audienceType, :startsAt, :expiresAt, :maxParticipants,
                     :status, :cancelledAt, :createdAt, :updatedAt)
                """)
                .param("id", id)
                .param("creatorId", creatorId)
                .param("title", title)
                .param("category", category)
                .param("locationText", locationText)
                .param("note", note)
                .param("audienceType", audienceType)
                .param("startsAt", startsAt)
                .param("expiresAt", expiresAt)
                .param("maxParticipants", maxParticipants)
                .param("status", status)
                .param("cancelledAt", cancelledAt)
                .param("createdAt", createdAt)
                .param("updatedAt", updatedAt)
                .update();
    }

    private void insertRecipient(UUID pingId, UUID recipientId, UUID friendshipId) {
        jdbcClient.sql("""
                INSERT INTO ping_recipients
                    (ping_id, recipient_id, friendship_id, created_at)
                VALUES
                    (:pingId, :recipientId, :friendshipId, :createdAt)
                """)
                .param("pingId", pingId)
                .param("recipientId", recipientId)
                .param("friendshipId", friendshipId)
                .param("createdAt", BASE_TIME)
                .update();
    }

    private void insertParticipant(
            UUID id,
            UUID pingId,
            UUID userId,
            UUID friendshipId,
            String status,
            OffsetDateTime joinedAt,
            OffsetDateTime leftAt,
            OffsetDateTime updatedAt
    ) {
        jdbcClient.sql("""
                INSERT INTO ping_participants
                    (id, ping_id, user_id, friendship_id,
                     status, joined_at, left_at, updated_at)
                VALUES
                    (:id, :pingId, :userId, :friendshipId,
                     :status, :joinedAt, :leftAt, :updatedAt)
                """)
                .param("id", id)
                .param("pingId", pingId)
                .param("userId", userId)
                .param("friendshipId", friendshipId)
                .param("status", status)
                .param("joinedAt", joinedAt)
                .param("leftAt", leftAt)
                .param("updatedAt", updatedAt)
                .update();
    }

    private void assertIndexDefinitionContains(
            String indexName,
            String columnFragment,
            String predicateFragment
    ) {
        String definition = jdbcClient.sql("""
                SELECT indexdef
                FROM pg_indexes
                WHERE schemaname = 'public'
                  AND indexname = :indexName
                """)
                .param("indexName", indexName)
                .query(String.class)
                .single();

        assertThat(definition).contains(columnFragment);

        String predicate = jdbcClient.sql("""
                SELECT pg_get_expr(idx.indpred, idx.indrelid)
                FROM pg_index idx
                JOIN pg_class cls ON cls.oid = idx.indexrelid
                JOIN pg_namespace ns ON ns.oid = cls.relnamespace
                WHERE ns.nspname = 'public'
                  AND cls.relname = :indexName
                """)
                .param("indexName", indexName)
                .query(String.class)
                .optional()
                .orElse(null);

        if (predicateFragment == null) {
            assertThat(predicate).isNull();
        } else {
            assertThat(predicate).contains(predicateFragment);
            assertThat(predicate.toLowerCase()).doesNotContain("now()");
        }
    }

    private void assertConstraintViolation(
            Runnable operation,
            String expectedSqlState,
            String expectedConstraint
    ) {
        PSQLException exception = postgresException(operation);
        assertThat(exception.getSQLState()).isEqualTo(expectedSqlState);
        assertThat(exception.getServerErrorMessage()).isNotNull();
        assertThat(exception.getServerErrorMessage().getConstraint())
                .isEqualTo(expectedConstraint);
    }

    private void assertNotNullViolation(
            String expectedTable,
            String expectedColumn,
            Runnable operation
    ) {
        PSQLException exception = postgresException(operation);
        assertThat(exception.getSQLState()).isEqualTo("23502");
        assertThat(exception.getServerErrorMessage()).isNotNull();
        assertThat(exception.getServerErrorMessage().getTable()).isEqualTo(expectedTable);
        assertThat(exception.getServerErrorMessage().getColumn()).isEqualTo(expectedColumn);
    }

    private void assertSqlState(Runnable operation, String expectedSqlState) {
        assertThat(postgresException(operation).getSQLState()).isEqualTo(expectedSqlState);
    }

    private PSQLException postgresException(Runnable operation) {
        Throwable throwable = catchThrowable(operation::run);
        assertThat(throwable)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasRootCauseInstanceOf(PSQLException.class);

        Throwable root = throwable;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return (PSQLException) root;
    }

    private int rowCount(String table, String column, UUID id) {
        return jdbcClient.sql("SELECT COUNT(*) FROM %s WHERE %s = :id".formatted(table, column))
                .param("id", id)
                .query(Integer.class)
                .single();
    }

    private static DataSource dataSource(PostgreSQLContainer<?> database) {
        return new DriverManagerDataSource(
                database.getJdbcUrl(),
                database.getUsername(),
                database.getPassword()
        );
    }

    private static Flyway flyway(DataSource dataSource, MigrationVersion target) {
        var config = Flyway.configure().dataSource(dataSource);
        if (target != null) {
            config.target(target);
        }
        return config.load();
    }

    private record ColumnMetadata(
            String tableName,
            String columnName,
            String dataType,
            Integer charMaxLength,
            String isNullable,
            String columnDefault
    ) {
    }
}
