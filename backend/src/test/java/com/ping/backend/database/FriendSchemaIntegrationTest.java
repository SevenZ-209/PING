package com.ping.backend.database;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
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
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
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
class FriendSchemaIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final OffsetDateTime CREATED_AT =
            OffsetDateTime.parse("2026-01-01T00:00:00Z");

    private static final OffsetDateTime RESOLVED_AT =
            CREATED_AT.plusHours(1);

    private static final UUID USER_A =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final UUID USER_B =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final UUID USER_C =
            UUID.fromString("00000000-0000-0000-0000-000000000003");

    @Autowired
    private JdbcClient jdbcClient;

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

    private UUID createUser() {
        return createUser(UUID.randomUUID());
    }

    private UUID createUser(UUID userId) {
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, :passwordHash, :displayName,
                     :createdAt, :updatedAt, :verifiedAt)
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", "Test User")
                .param("createdAt", CREATED_AT)
                .param("updatedAt", CREATED_AT)
                .param("verifiedAt", CREATED_AT)
                .update();

        createdUserIds.add(userId);
        return userId;
    }

    private void deleteUser(UUID userId) {
        jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                .param("userId", userId)
                .update();
        createdUserIds.remove(userId);
    }

    private void insertProfile(
            UUID userId,
            String username,
            String bio,
            String avatarObjectKey,
            String visibility,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
        jdbcClient.sql("""
                INSERT INTO user_profiles
                    (user_id, username, bio, avatar_object_key,
                     friend_list_visibility, created_at, updated_at)
                VALUES
                    (:userId, :username, :bio, :avatarObjectKey,
                     :visibility, :createdAt, :updatedAt)
                """)
                .param("userId", userId)
                .param("username", username)
                .param("bio", bio)
                .param("avatarObjectKey", avatarObjectKey)
                .param("visibility", visibility)
                .param("createdAt", createdAt)
                .param("updatedAt", updatedAt)
                .update();
    }

    private void insertProfile(UUID userId, String username) {
        insertProfile(
                userId,
                username,
                null,
                null,
                "PRIVATE",
                CREATED_AT,
                CREATED_AT
        );
    }

    private void insertProfileWithDefaultVisibility(
            UUID userId,
            String username
    ) {
        jdbcClient.sql("""
                INSERT INTO user_profiles
                    (user_id, username, created_at, updated_at)
                VALUES
                    (:userId, :username, :createdAt, :updatedAt)
                """)
                .param("userId", userId)
                .param("username", username)
                .param("createdAt", CREATED_AT)
                .param("updatedAt", CREATED_AT)
                .update();
    }

    private void insertRequest(
            UUID id,
            UUID requesterId,
            UUID recipientId,
            String status,
            OffsetDateTime createdAt,
            OffsetDateTime resolvedAt
    ) {
        jdbcClient.sql("""
                INSERT INTO friend_requests
                    (id, requester_id, recipient_id,
                     status, created_at, resolved_at)
                VALUES
                    (:id, :requesterId, :recipientId,
                     :status, :createdAt, :resolvedAt)
                """)
                .param("id", id)
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("status", status)
                .param("createdAt", createdAt)
                .param("resolvedAt", resolvedAt)
                .update();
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

    private void insertBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                INSERT INTO user_blocks
                    (blocker_id, blocked_id, created_at)
                VALUES
                    (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", CREATED_AT)
                .update();
    }

    private void assertConstraintViolation(
            Runnable operation,
            String expectedSqlState,
            String expectedConstraint
    ) {
        PSQLException exception = postgresException(operation);

        assertThat(exception.getSQLState())
                .isEqualTo(expectedSqlState);
        assertThat(exception.getServerErrorMessage())
                .isNotNull();
        assertThat(exception.getServerErrorMessage().getConstraint())
                .isEqualTo(expectedConstraint);
    }

    private void assertSqlState(
            Runnable operation,
            String expectedSqlState
    ) {
        assertThat(postgresException(operation).getSQLState())
                .isEqualTo(expectedSqlState);
    }

    private PSQLException postgresException(Runnable operation) {
        Throwable throwable = catchThrowable(operation::run);

        assertThat(throwable)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasRootCauseInstanceOf(PSQLException.class);

        Throwable rootCause = throwable;
        while (rootCause.getCause() != null) {
            rootCause = rootCause.getCause();
        }

        return (PSQLException) rootCause;
    }

    private int countRows(String tableName) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + tableName)
                .query(Integer.class)
                .single();
    }

    private boolean rowExistsById(
            String tableName,
            String idColumn,
            UUID id
    ) {
        return jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM %s
                    WHERE %s = :id
                )
                """.formatted(tableName, idColumn))
                .param("id", id)
                .query(Boolean.class)
                .single();
    }

    private boolean blockExists(UUID blockerId, UUID blockedId) {
        return jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM user_blocks
                    WHERE blocker_id = :blockerId
                      AND blocked_id = :blockedId
                )
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .query(Boolean.class)
                .single();
    }

    @Test
    void schema_appliesMigrationsOneThroughFour() {
        var versions = jdbcClient.sql("""
                SELECT version
                FROM flyway_schema_history
                WHERE success = true
                ORDER BY installed_rank
                """)
                .query(String.class)
                .list();

        assertThat(versions).contains("1", "2", "3", "4");
    }

    @Test
    void schema_containsAllFourBusinessTables() {
        var tables = jdbcClient.sql("""
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = 'public'
                  AND table_name IN (
                      'user_profiles',
                      'friend_requests',
                      'friendships',
                      'user_blocks'
                  )
                """)
                .query(String.class)
                .list();

        assertThat(tables).containsExactlyInAnyOrder(
                "user_profiles",
                "friend_requests",
                "friendships",
                "user_blocks"
        );
    }

    @Test
    void schema_containsRequiredNamedConstraints() {
        var constraints = jdbcClient.sql("""
                SELECT constraint_name
                FROM information_schema.table_constraints
                WHERE table_schema = 'public'
                  AND table_name IN (
                      'user_profiles',
                      'friend_requests',
                      'friendships',
                      'user_blocks'
                  )
                """)
                .query(String.class)
                .list();

        assertThat(constraints).contains(
                "pk_user_profiles",
                "fk_user_profiles_user",
                "uq_user_profiles_username",
                "chk_user_profiles_username_length",
                "chk_user_profiles_username_characters",
                "chk_user_profiles_username_boundaries",
                "chk_user_profiles_username_separators",
                "chk_user_profiles_avatar_object_key",
                "chk_user_profiles_visibility",
                "chk_user_profiles_timestamps",
                "pk_friend_requests",
                "fk_friend_requests_requester",
                "fk_friend_requests_recipient",
                "chk_friend_requests_not_self",
                "chk_friend_requests_status",
                "chk_friend_requests_resolution_state",
                "chk_friend_requests_resolution_time",
                "pk_friendships",
                "fk_friendships_user_low",
                "fk_friendships_user_high",
                "fk_friendships_ended_by",
                "chk_friendships_canonical_pair",
                "chk_friendships_end_reason",
                "chk_friendships_end_metadata",
                "chk_friendships_ended_by_member",
                "chk_friendships_end_time",
                "pk_user_blocks",
                "fk_user_blocks_blocker",
                "fk_user_blocks_blocked",
                "chk_user_blocks_not_self"
        );
    }

    @Test
    void schema_containsRequiredIndexesAndPredicates() {
        var indexes = jdbcClient.sql("""
                SELECT indexname
                FROM pg_indexes
                WHERE schemaname = 'public'
                  AND tablename IN (
                      'user_profiles',
                      'friend_requests',
                      'friendships',
                      'user_blocks'
                  )
                """)
                .query(String.class)
                .list();

        assertThat(indexes).containsExactlyInAnyOrder(
                "pk_user_profiles",
                "uq_user_profiles_username",
                "pk_friend_requests",
                "uq_friend_requests_pending_pair",
                "idx_friend_requests_requester_id",
                "idx_friend_requests_recipient_id",
                "idx_friend_requests_pending_incoming",
                "idx_friend_requests_pending_outgoing",
                "idx_friend_requests_declined_cooldown",
                "pk_friendships",
                "uq_friendships_active_pair",
                "idx_friendships_pair_history",
                "idx_friendships_user_high_id",
                "idx_friendships_ended_by",
                "idx_friendships_active_user_high",
                "pk_user_blocks",
                "idx_user_blocks_blocked_id"
        );

        assertIndexPredicate(
                "uq_friend_requests_pending_pair",
                "PENDING"
        );
        assertIndexPredicate(
                "idx_friend_requests_pending_incoming",
                "PENDING"
        );
        assertIndexPredicate(
                "idx_friend_requests_pending_outgoing",
                "PENDING"
        );
        assertIndexPredicate(
                "idx_friend_requests_declined_cooldown",
                "DECLINED"
        );
        assertIndexPredicate(
                "uq_friendships_active_pair",
                "ended_at IS NULL"
        );
        assertIndexPredicate(
                "idx_friendships_active_user_high",
                "ended_at IS NULL"
        );
    }

    private void assertIndexPredicate(
            String indexName,
            String expectedFragment
    ) {
        String predicate = jdbcClient.sql("""
                SELECT pg_get_expr(index.indpred, index.indrelid)
                FROM pg_index index
                JOIN pg_class index_class
                    ON index_class.oid = index.indexrelid
                JOIN pg_namespace namespace
                    ON namespace.oid = index_class.relnamespace
                WHERE namespace.nspname = 'public'
                  AND index_class.relname = :indexName
                """)
                .param("indexName", indexName)
                .query(String.class)
                .single();

        assertThat(predicate).contains(expectedFragment);
    }

    @Test
    void existingUser_withoutProfile_remainsValid() {
        UUID userId = createUser();

        Integer profileCount = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(Integer.class)
                .single();

        assertThat(profileCount).isZero();
    }

    @Test
    void usernameColumn_usesCCollation() {
        String collation = jdbcClient.sql("""
                SELECT pg_coll.collname
                FROM pg_attribute pg_attr
                JOIN pg_class pg_cls
                    ON pg_cls.oid = pg_attr.attrelid
                JOIN pg_namespace pg_ns
                    ON pg_ns.oid = pg_cls.relnamespace
                JOIN pg_collation pg_coll
                    ON pg_coll.oid = pg_attr.attcollation
                WHERE pg_ns.nspname = 'public'
                  AND pg_cls.relname = 'user_profiles'
                  AND pg_attr.attname = 'username'
                """)
                .query(String.class)
                .single();

        assertThat(collation).isEqualTo("C");
    }

    @Test
    void unaccent_isInstalledInPublicAndNormalizesVietnameseCharacters() {
        String schema = jdbcClient.sql("""
                SELECT namespace.nspname
                FROM pg_extension extension
                JOIN pg_namespace namespace
                    ON namespace.oid = extension.extnamespace
                WHERE extension.extname = 'unaccent'
                """)
                .query(String.class)
                .single();

        String normalized = jdbcClient.sql("""
                SELECT public.unaccent(lower('Đặng Đỗ'))
                """)
                .query(String.class)
                .single();

        assertThat(schema).isEqualTo("public");
        assertThat(normalized).isEqualTo("dang do");
    }

    @Test
    void insertProfile_validData_succeeds() {
        UUID userId = createUser();

        insertProfile(
                userId,
                "ping.user",
                "Available for coffee",
                "avatars/user/profile.png",
                "FRIENDS_ONLY",
                CREATED_AT,
                RESOLVED_AT
        );

        var result = jdbcClient.sql("""
                SELECT username, friend_list_visibility
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> List.of(
                        row.getString("username"),
                        row.getString("friend_list_visibility")
                ))
                .single();

        assertThat(result).containsExactly("ping.user", "FRIENDS_ONLY");
    }

    @Test
    void insertProfile_duplicateUser_rejects() {
        UUID userId = createUser();
        insertProfile(userId, "first.user");

        assertConstraintViolation(
                () -> insertProfile(userId, "second.user"),
                "23505",
                "pk_user_profiles"
        );
    }

    @Test
    void insertProfile_missingUser_rejects() {
        assertConstraintViolation(
                () -> insertProfile(UUID.randomUUID(), "missing.user"),
                "23503",
                "fk_user_profiles_user"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "abc",
            "abcdefghijklmnopqrstuvwx"
    })
    void insertProfile_usernameLengthBoundary_succeeds(String username) {
        insertProfile(createUser(), username);
    }

    @ParameterizedTest(name = "{0} violates {1}")
    @MethodSource("invalidUsernames")
    void insertProfile_invalidUsername_rejects(
            String username,
            String expectedConstraint
    ) {
        UUID userId = createUser();

        assertConstraintViolation(
                () -> insertProfile(userId, username),
                "23514",
                expectedConstraint
        );
    }

    @Test
    void insertProfile_usernameLongerThanColumnLimit_rejects() {
        assertSqlState(
                () -> insertProfile(
                        createUser(),
                        "abcdefghijklmnopqrstuvwxy"
                ),
                "22001"
        );
    }

    private static Stream<Arguments> invalidUsernames() {
        return Stream.of(
                Arguments.of("a1", "chk_user_profiles_username_length"),
                Arguments.of("aBc", "chk_user_profiles_username_characters"),
                Arguments.of("ađc", "chk_user_profiles_username_characters"),
                Arguments.of("a@c", "chk_user_profiles_username_characters"),
                Arguments.of("a c", "chk_user_profiles_username_characters"),
                Arguments.of("a-c", "chk_user_profiles_username_characters"),
                Arguments.of(".abc", "chk_user_profiles_username_boundaries"),
                Arguments.of("abc_", "chk_user_profiles_username_boundaries"),
                Arguments.of("ab..cd", "chk_user_profiles_username_separators"),
                Arguments.of("ab__cd", "chk_user_profiles_username_separators"),
                Arguments.of("ab._cd", "chk_user_profiles_username_separators"),
                Arguments.of("ab_.cd", "chk_user_profiles_username_separators")
        );
    }

    @Test
    void insertProfile_duplicateUsername_rejects() {
        insertProfile(createUser(), "unique.user");
        UUID secondUserId = createUser();

        assertConstraintViolation(
                () -> insertProfile(secondUserId, "unique.user"),
                "23505",
                "uq_user_profiles_username"
        );
    }

    @Test
    void insertProfile_omittedVisibility_defaultsToPrivate() {
        UUID userId = createUser();
        insertProfileWithDefaultVisibility(userId, "private.user");

        String visibility = jdbcClient.sql("""
                SELECT friend_list_visibility
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(String.class)
                .single();

        assertThat(visibility).isEqualTo("PRIVATE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PRIVATE", "FRIENDS_ONLY", "PUBLIC"})
    void insertProfile_eachVisibility_succeeds(String visibility) {
        UUID userId = createUser();

        insertProfile(
                userId,
                "visibility." + visibility.toLowerCase(),
                null,
                null,
                visibility,
                CREATED_AT,
                CREATED_AT
        );
    }

    @Test
    void insertProfile_invalidVisibility_rejects() {
        UUID userId = createUser();

        assertConstraintViolation(
                () -> insertProfile(
                        userId,
                        "invalid.visibility",
                        null,
                        null,
                        "FRIENDS",
                        CREATED_AT,
                        CREATED_AT
                ),
                "23514",
                "chk_user_profiles_visibility"
        );
    }

    @Test
    void insertProfile_nullVisibility_rejects() {
        UUID userId = createUser();

        assertSqlState(
                () -> insertProfile(
                        userId,
                        "null.visibility",
                        null,
                        null,
                        null,
                        CREATED_AT,
                        CREATED_AT
                ),
                "23502"
        );
    }

    @Test
    void insertProfile_updatedBeforeCreation_rejects() {
        UUID userId = createUser();

        assertConstraintViolation(
                () -> insertProfile(
                        userId,
                        "invalid.time",
                        null,
                        null,
                        "PRIVATE",
                        CREATED_AT,
                        CREATED_AT.minusSeconds(1)
                ),
                "23514",
                "chk_user_profiles_timestamps"
        );
    }

    @Test
    void insertProfile_nullAndValidAvatarObjectKeys_succeed() {
        insertProfile(createUser(), "null.avatar");

        insertProfile(
                createUser(),
                "valid.avatar",
                null,
                " avatars/user.png ",
                "PRIVATE",
                CREATED_AT,
                CREATED_AT
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t", " \t\r\n "})
    void insertProfile_blankAvatarObjectKey_rejects(String objectKey) {
        UUID userId = createUser();

        assertConstraintViolation(
                () -> insertProfile(
                        userId,
                        "blank.avatar",
                        null,
                        objectKey,
                        "PRIVATE",
                        CREATED_AT,
                        CREATED_AT
                ),
                "23514",
                "chk_user_profiles_avatar_object_key"
        );
    }

    @Test
    void insertProfile_bioAndAvatarLengthBoundaries_succeed() {
        insertProfile(
                createUser(),
                "length.boundary",
                "b".repeat(160),
                "a".repeat(512),
                "PRIVATE",
                CREATED_AT,
                CREATED_AT
        );
    }

    @Test
    void insertProfile_bioOverMaximum_rejects() {
        UUID userId = createUser();

        assertSqlState(
                () -> insertProfile(
                        userId,
                        "long.bio",
                        "b".repeat(161),
                        null,
                        "PRIVATE",
                        CREATED_AT,
                        CREATED_AT
                ),
                "22001"
        );
    }

    @Test
    void insertProfile_avatarObjectKeyOverMaximum_rejects() {
        UUID userId = createUser();

        assertSqlState(
                () -> insertProfile(
                        userId,
                        "long.avatar",
                        null,
                        "a".repeat(513),
                        "PRIVATE",
                        CREATED_AT,
                        CREATED_AT
                ),
                "22001"
        );
    }

    @Test
    void deleteUser_cascadesProfile() {
        UUID userId = createUser();
        UUID controlUserId = createUser();
        insertProfile(userId, "cascade.profile");
        insertProfile(controlUserId, "control.profile");

        deleteUser(userId);

        assertThat(rowExistsById(
                "user_profiles", "user_id", userId
        )).isFalse();
        assertThat(rowExistsById(
                "user_profiles", "user_id", controlUserId
        )).isTrue();
        assertThat(rowExistsById(
                "users", "id", userId
        )).isFalse();
        assertThat(rowExistsById(
                "users", "id", controlUserId
        )).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
            "PENDING, false",
            "ACCEPTED, true",
            "DECLINED, true",
            "CANCELLED, true",
            "BLOCKED, true"
    })
    void insertRequest_eachApprovedStatus_succeeds(
            String status,
            boolean terminal
    ) {
        createUser(USER_A);
        createUser(USER_B);

        insertRequest(
                UUID.randomUUID(),
                USER_A,
                USER_B,
                status,
                CREATED_AT,
                terminal ? RESOLVED_AT : null
        );
    }

    @Test
    void insertRequest_invalidStatus_rejects() {
        createUser(USER_A);
        createUser(USER_B);

        assertSqlState(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        "EXPIRED",
                        CREATED_AT,
                        RESOLVED_AT
                ),
                "23514"
        );
    }

    @Test
    void insertRequest_nullStatus_rejects() {
        createUser(USER_A);
        createUser(USER_B);

        assertSqlState(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        null,
                        CREATED_AT,
                        null
                ),
                "23502"
        );
    }

    @Test
    void insertRequest_selfRequest_rejects() {
        createUser(USER_A);

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_A,
                        "PENDING",
                        CREATED_AT,
                        null
                ),
                "23514",
                "chk_friend_requests_not_self"
        );
    }

    @Test
    void insertRequest_missingRequester_rejects() {
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        "PENDING",
                        CREATED_AT,
                        null
                ),
                "23503",
                "fk_friend_requests_requester"
        );
    }

    @Test
    void insertRequest_missingRecipient_rejects() {
        createUser(USER_A);

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        "PENDING",
                        CREATED_AT,
                        null
                ),
                "23503",
                "fk_friend_requests_recipient"
        );
    }

    @Test
    void insertRequest_pendingWithResolution_rejects() {
        createUser(USER_A);
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        "PENDING",
                        CREATED_AT,
                        RESOLVED_AT
                ),
                "23514",
                "chk_friend_requests_resolution_state"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ACCEPTED",
            "DECLINED",
            "CANCELLED",
            "BLOCKED"
    })
    void insertRequest_terminalWithoutResolution_rejects(String status) {
        createUser(USER_A);
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        status,
                        CREATED_AT,
                        null
                ),
                "23514",
                "chk_friend_requests_resolution_state"
        );
    }

    @Test
    void insertRequest_resolutionBeforeCreation_rejects() {
        createUser(USER_A);
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        "DECLINED",
                        CREATED_AT,
                        CREATED_AT.minusSeconds(1)
                ),
                "23514",
                "chk_friend_requests_resolution_time"
        );
    }

    @Test
    void insertRequest_duplicatePendingSameDirection_rejects() {
        createUser(USER_A);
        createUser(USER_B);
        insertRequest(
                UUID.randomUUID(), USER_A, USER_B,
                "PENDING", CREATED_AT, null
        );

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(), USER_A, USER_B,
                        "PENDING", CREATED_AT, null
                ),
                "23505",
                "uq_friend_requests_pending_pair"
        );
    }

    @Test
    void insertRequest_duplicatePendingOppositeDirection_rejects() {
        createUser(USER_A);
        createUser(USER_B);
        insertRequest(
                UUID.randomUUID(), USER_A, USER_B,
                "PENDING", CREATED_AT, null
        );

        assertConstraintViolation(
                () -> insertRequest(
                        UUID.randomUUID(), USER_B, USER_A,
                        "PENDING", CREATED_AT, null
                ),
                "23505",
                "uq_friend_requests_pending_pair"
        );
    }

    @Test
    void insertRequest_historicalRowsThenNewPending_succeeds() {
        createUser(USER_A);
        createUser(USER_B);

        insertRequest(
                UUID.randomUUID(), USER_A, USER_B,
                "DECLINED", CREATED_AT, RESOLVED_AT
        );
        insertRequest(
                UUID.randomUUID(), USER_B, USER_A,
                "CANCELLED", RESOLVED_AT, RESOLVED_AT.plusHours(1)
        );
        insertRequest(
                UUID.randomUUID(), USER_A, USER_B,
                "PENDING", RESOLVED_AT.plusHours(2), null
        );

        assertThat(countRows("friend_requests")).isEqualTo(3);
    }

    @Test
    void deleteUser_cascadesRequestsFromBothDirections() {
        createUser(USER_A);
        createUser(USER_B);
        createUser(USER_C);
        UUID outgoingRequestId = UUID.randomUUID();
        UUID incomingRequestId = UUID.randomUUID();
        UUID controlRequestId = UUID.randomUUID();

        insertRequest(
                outgoingRequestId, USER_A, USER_B,
                "PENDING", CREATED_AT, null
        );
        insertRequest(
                incomingRequestId, USER_C, USER_A,
                "DECLINED", CREATED_AT, RESOLVED_AT
        );
        insertRequest(
                controlRequestId, USER_B, USER_C,
                "ACCEPTED", CREATED_AT, RESOLVED_AT
        );

        deleteUser(USER_A);

        assertThat(rowExistsById(
                "friend_requests", "id", outgoingRequestId
        )).isFalse();
        assertThat(rowExistsById(
                "friend_requests", "id", incomingRequestId
        )).isFalse();
        assertThat(rowExistsById(
                "friend_requests", "id", controlRequestId
        )).isTrue();
        assertThat(rowExistsById("users", "id", USER_A)).isFalse();
        assertThat(rowExistsById("users", "id", USER_B)).isTrue();
        assertThat(rowExistsById("users", "id", USER_C)).isTrue();
    }

    @Test
    void insertFriendship_validCanonicalActive_succeeds() {
        createUser(USER_A);
        createUser(USER_B);

        insertFriendship(
                UUID.randomUUID(),
                USER_A,
                USER_B,
                CREATED_AT,
                null,
                null,
                null
        );
    }

    @Test
    void insertFriendship_selfFriendship_rejects() {
        createUser(USER_A);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(),
                        USER_A,
                        USER_A,
                        CREATED_AT,
                        null,
                        null,
                        null
                ),
                "23514",
                "chk_friendships_canonical_pair"
        );
    }

    @Test
    void insertFriendship_reversedPair_rejects() {
        createUser(USER_A);
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(),
                        USER_B,
                        USER_A,
                        CREATED_AT,
                        null,
                        null,
                        null
                ),
                "23514",
                "chk_friendships_canonical_pair"
        );
    }

    @Test
    void insertFriendship_missingLowUser_rejects() {
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        CREATED_AT,
                        null,
                        null,
                        null
                ),
                "23503",
                "fk_friendships_user_low"
        );
    }

    @Test
    void insertFriendship_missingHighUser_rejects() {
        createUser(USER_A);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        CREATED_AT,
                        null,
                        null,
                        null
                ),
                "23503",
                "fk_friendships_user_high"
        );
    }

    @Test
    void insertFriendship_duplicateActivePair_rejects() {
        createUser(USER_A);
        createUser(USER_B);
        insertFriendship(
                UUID.randomUUID(), USER_A, USER_B,
                CREATED_AT, null, null, null
        );

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(), USER_A, USER_B,
                        RESOLVED_AT, null, null, null
                ),
                "23505",
                "uq_friendships_active_pair"
        );
    }

    @Test
    void insertFriendship_historicalThenNewActive_succeeds() {
        createUser(USER_A);
        createUser(USER_B);

        insertFriendship(
                UUID.randomUUID(), USER_A, USER_B,
                CREATED_AT, RESOLVED_AT, USER_A, "UNFRIENDED"
        );
        insertFriendship(
                UUID.randomUUID(), USER_A, USER_B,
                RESOLVED_AT.plusHours(1), null, null, null
        );

        assertThat(countRows("friendships")).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNFRIENDED", "BLOCKED"})
    void insertFriendship_eachValidEndReason_succeeds(String endReason) {
        createUser(USER_A);
        createUser(USER_B);

        insertFriendship(
                UUID.randomUUID(), USER_A, USER_B,
                CREATED_AT, RESOLVED_AT, USER_B, endReason
        );
    }

    @ParameterizedTest
    @CsvSource({
            "true, false, false",
            "false, true, false",
            "false, false, true",
            "true, true, false",
            "true, false, true",
            "false, true, true"
    })
    void insertFriendship_partialEndMetadata_rejects(
            boolean hasEndedAt,
            boolean hasEndedBy,
            boolean hasEndReason
    ) {
        createUser(USER_A);
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(),
                        USER_A,
                        USER_B,
                        CREATED_AT,
                        hasEndedAt ? RESOLVED_AT : null,
                        hasEndedBy ? USER_A : null,
                        hasEndReason ? "UNFRIENDED" : null
                ),
                "23514",
                "chk_friendships_end_metadata"
        );
    }

    @Test
    void insertFriendship_invalidEndReason_rejects() {
        createUser(USER_A);
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(), USER_A, USER_B,
                        CREATED_AT, RESOLVED_AT, USER_A, "EXPIRED"
                ),
                "23514",
                "chk_friendships_end_reason"
        );
    }

    @Test
    void insertFriendship_nonMemberEndedBy_rejects() {
        createUser(USER_A);
        createUser(USER_B);
        createUser(USER_C);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(), USER_A, USER_B,
                        CREATED_AT, RESOLVED_AT, USER_C, "BLOCKED"
                ),
                "23514",
                "chk_friendships_ended_by_member"
        );
    }

    @Test
    void insertFriendship_endBeforeCreation_rejects() {
        createUser(USER_A);
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertFriendship(
                        UUID.randomUUID(), USER_A, USER_B,
                        CREATED_AT, CREATED_AT.minusSeconds(1),
                        USER_A, "UNFRIENDED"
                ),
                "23514",
                "chk_friendships_end_time"
        );
    }

    @Test
    void deleteUser_cascadesActiveAndHistoricalFriendships() {
        createUser(USER_A);
        createUser(USER_B);
        createUser(USER_C);
        UUID activeFriendshipId = UUID.randomUUID();
        UUID historicalFriendshipId = UUID.randomUUID();
        UUID controlFriendshipId = UUID.randomUUID();

        insertFriendship(
                activeFriendshipId, USER_A, USER_B,
                CREATED_AT, null, null, null
        );
        insertFriendship(
                historicalFriendshipId, USER_B, USER_C,
                CREATED_AT, RESOLVED_AT, USER_B, "BLOCKED"
        );
        insertFriendship(
                controlFriendshipId, USER_A, USER_C,
                CREATED_AT, null, null, null
        );

        deleteUser(USER_B);

        assertThat(rowExistsById(
                "friendships", "id", activeFriendshipId
        )).isFalse();
        assertThat(rowExistsById(
                "friendships", "id", historicalFriendshipId
        )).isFalse();
        assertThat(rowExistsById(
                "friendships", "id", controlFriendshipId
        )).isTrue();
        assertThat(rowExistsById("users", "id", USER_A)).isTrue();
        assertThat(rowExistsById("users", "id", USER_B)).isFalse();
        assertThat(rowExistsById("users", "id", USER_C)).isTrue();
    }

    @Test
    void insertBlock_validDirectionalBlock_succeeds() {
        createUser(USER_A);
        createUser(USER_B);

        insertBlock(USER_A, USER_B);

        assertThat(countRows("user_blocks")).isEqualTo(1);
    }

    @Test
    void insertBlock_duplicateDirection_rejects() {
        createUser(USER_A);
        createUser(USER_B);
        insertBlock(USER_A, USER_B);

        assertConstraintViolation(
                () -> insertBlock(USER_A, USER_B),
                "23505",
                "pk_user_blocks"
        );
    }

    @Test
    void insertBlock_mutualDirections_succeedIndependently() {
        createUser(USER_A);
        createUser(USER_B);

        insertBlock(USER_A, USER_B);
        insertBlock(USER_B, USER_A);

        assertThat(countRows("user_blocks")).isEqualTo(2);
    }

    @Test
    void insertBlock_selfBlock_rejects() {
        createUser(USER_A);

        assertConstraintViolation(
                () -> insertBlock(USER_A, USER_A),
                "23514",
                "chk_user_blocks_not_self"
        );
    }

    @Test
    void insertBlock_missingBlocker_rejects() {
        createUser(USER_B);

        assertConstraintViolation(
                () -> insertBlock(USER_A, USER_B),
                "23503",
                "fk_user_blocks_blocker"
        );
    }

    @Test
    void insertBlock_missingBlockedUser_rejects() {
        createUser(USER_A);

        assertConstraintViolation(
                () -> insertBlock(USER_A, USER_B),
                "23503",
                "fk_user_blocks_blocked"
        );
    }

    @Test
    void deleteBlock_removesOnlyOneDirection() {
        createUser(USER_A);
        createUser(USER_B);
        insertBlock(USER_A, USER_B);
        insertBlock(USER_B, USER_A);

        int deletedRows = jdbcClient.sql("""
                DELETE FROM user_blocks
                WHERE blocker_id = :blockerId
                  AND blocked_id = :blockedId
                """)
                .param("blockerId", USER_A)
                .param("blockedId", USER_B)
                .update();

        assertThat(deletedRows).isEqualTo(1);
        assertThat(blockExists(USER_A, USER_B)).isFalse();
        assertThat(blockExists(USER_B, USER_A)).isTrue();
    }

    @Test
    void deleteUser_cascadesBlocksFromBothDirections() {
        createUser(USER_A);
        createUser(USER_B);
        createUser(USER_C);
        insertBlock(USER_A, USER_B);
        insertBlock(USER_C, USER_A);
        insertBlock(USER_B, USER_C);

        deleteUser(USER_A);

        assertThat(blockExists(USER_A, USER_B)).isFalse();
        assertThat(blockExists(USER_C, USER_A)).isFalse();
        assertThat(blockExists(USER_B, USER_C)).isTrue();
        assertThat(rowExistsById("users", "id", USER_A)).isFalse();
        assertThat(rowExistsById("users", "id", USER_B)).isTrue();
        assertThat(rowExistsById("users", "id", USER_C)).isTrue();
    }

    @Test
    void migrateFromV3ToV4_preservesAuthenticationData() {
        try (PostgreSQLContainer<?> database = new PostgreSQLContainer<>(
                "postgres:17"
        )) {
            database.start();
            DataSource dataSource = dataSource(database);
            JdbcClient upgradeJdbc = JdbcClient.create(dataSource);

            flyway(dataSource, MigrationVersion.fromVersion("3"))
                    .migrate();

            UUID userId = UUID.randomUUID();
            UUID identityId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            UUID refreshTokenId = UUID.randomUUID();
            UUID verificationTokenId = UUID.randomUUID();

            upgradeJdbc.sql("""
                    INSERT INTO users
                        (id, email, password_hash, display_name,
                         created_at, updated_at, email_verified_at)
                    VALUES
                        (:id, :email, NULL, :displayName,
                         :createdAt, :updatedAt, :verifiedAt)
                    """)
                    .param("id", userId)
                    .param("email", "upgrade@example.com")
                    .param("displayName", "Upgrade User")
                    .param("createdAt", CREATED_AT)
                    .param("updatedAt", CREATED_AT.plusMinutes(5))
                    .param("verifiedAt", CREATED_AT.plusMinutes(10))
                    .update();

            upgradeJdbc.sql("""
                    INSERT INTO user_identities
                        (id, user_id, provider, provider_subject, created_at)
                    VALUES
                        (:id, :userId, :provider, :providerSubject, :createdAt)
                    """)
                    .param("id", identityId)
                    .param("userId", userId)
                    .param("provider", "GOOGLE")
                    .param("providerSubject", "google-upgrade-subject")
                    .param("createdAt", CREATED_AT.plusMinutes(15))
                    .update();

            upgradeJdbc.sql("""
                    INSERT INTO auth_sessions
                        (id, user_id, created_at, expires_at,
                         revoked_at, last_used_at)
                    VALUES
                        (:id, :userId, :createdAt, :expiresAt,
                         NULL, :lastUsedAt)
                    """)
                    .param("id", sessionId)
                    .param("userId", userId)
                    .param("createdAt", CREATED_AT.plusMinutes(20))
                    .param("expiresAt", CREATED_AT.plusDays(90))
                    .param("lastUsedAt", CREATED_AT.plusHours(1))
                    .update();

            upgradeJdbc.sql("""
                    INSERT INTO auth_refresh_tokens
                        (id, session_id, token_hash,
                         created_at, expires_at, consumed_at)
                    VALUES
                        (:id, :sessionId, :tokenHash,
                         :createdAt, :expiresAt, :consumedAt)
                    """)
                    .param("id", refreshTokenId)
                    .param("sessionId", sessionId)
                    .param("tokenHash", "a".repeat(64))
                    .param("createdAt", CREATED_AT.plusMinutes(30))
                    .param("expiresAt", CREATED_AT.plusDays(30))
                    .param("consumedAt", CREATED_AT.plusHours(2))
                    .update();

            upgradeJdbc.sql("""
                    INSERT INTO email_verification_tokens
                        (id, user_id, token_hash,
                         created_at, expires_at,
                         consumed_at, invalidated_at)
                    VALUES
                        (:id, :userId, :tokenHash,
                         :createdAt, :expiresAt,
                         NULL, :invalidatedAt)
                    """)
                    .param("id", verificationTokenId)
                    .param("userId", userId)
                    .param("tokenHash", "b".repeat(64))
                    .param("createdAt", CREATED_AT.plusMinutes(40))
                    .param("expiresAt", CREATED_AT.plusDays(1))
                    .param("invalidatedAt", CREATED_AT.plusHours(3))
                    .update();

            UpgradeSnapshot beforeMigration = captureUpgradeSnapshot(
                    upgradeJdbc,
                    userId,
                    identityId,
                    sessionId,
                    refreshTokenId,
                    verificationTokenId
            );

            flyway(dataSource, MigrationVersion.fromVersion("4"))
                    .migrate();

            UpgradeSnapshot afterMigration = captureUpgradeSnapshot(
                    upgradeJdbc,
                    userId,
                    identityId,
                    sessionId,
                    refreshTokenId,
                    verificationTokenId
            );

            var versions = upgradeJdbc.sql("""
                    SELECT version
                    FROM flyway_schema_history
                    WHERE success = true
                    ORDER BY installed_rank
                    """)
                    .query(String.class)
                    .list();

            assertThat(versions).containsExactly("1", "2", "3", "4");
            assertThat(beforeMigration.user().passwordHash()).isNull();
            assertThat(beforeMigration.identity().userId()).isEqualTo(userId);
            assertThat(beforeMigration.session().revokedAt()).isNull();
            assertThat(beforeMigration.refreshToken().consumedAt()).isNotNull();
            assertThat(beforeMigration.verificationToken().consumedAt()).isNull();
            assertThat(beforeMigration.verificationToken().invalidatedAt())
                    .isNotNull();
            assertThat(afterMigration).isEqualTo(beforeMigration);
            assertThat(upgradeJdbc.sql(
                    "SELECT COUNT(*) FROM user_profiles"
            ).query(Integer.class).single()).isZero();
        }
    }

    @Test
    void migrateV4_unaccentAlreadyInPublic_succeeds() {
        try (PostgreSQLContainer<?> database = new PostgreSQLContainer<>(
                "postgres:17"
        )) {
            database.start();
            DataSource dataSource = dataSource(database);
            JdbcClient migrationJdbc = JdbcClient.create(dataSource);

            migrationJdbc.sql(
                    "CREATE EXTENSION unaccent WITH SCHEMA public"
            ).update();

            flyway(dataSource, null).migrate();

            String schema = migrationJdbc.sql("""
                    SELECT namespace.nspname
                    FROM pg_extension extension
                    JOIN pg_namespace namespace
                        ON namespace.oid = extension.extnamespace
                    WHERE extension.extname = 'unaccent'
                    """)
                    .query(String.class)
                    .single();

            assertThat(schema).isEqualTo("public");
            assertThat(migrationJdbc.sql("SELECT COUNT(*) FROM user_profiles")
                    .query(Integer.class).single()).isZero();
        }
    }

    @Test
    void migrateV4_unaccentInAnotherSchema_failsClearly() {
        try (PostgreSQLContainer<?> database = new PostgreSQLContainer<>(
                "postgres:17"
        )) {
            database.start();
            DataSource dataSource = dataSource(database);
            JdbcClient migrationJdbc = JdbcClient.create(dataSource);

            migrationJdbc.sql("CREATE SCHEMA extensions").update();
            migrationJdbc.sql(
                    "CREATE EXTENSION unaccent WITH SCHEMA extensions"
            ).update();

            Throwable throwable = catchThrowable(
                    () -> flyway(dataSource, null).migrate()
            );

            assertThat(throwable)
                    .isInstanceOf(FlywayException.class);
            assertThat(allMessages(throwable)).contains(
                    "PING V4 requires extension \"unaccent\" "
                            + "in schema \"public\"; "
                            + "found schema \"extensions\""
            );
            assertThat(migrationJdbc.sql(
                    "SELECT to_regclass('public.user_profiles') IS NULL"
            ).query(Boolean.class).single()).isTrue();
        }
    }

    private static UpgradeSnapshot captureUpgradeSnapshot(
            JdbcClient jdbc,
            UUID userId,
            UUID identityId,
            UUID sessionId,
            UUID refreshTokenId,
            UUID verificationTokenId
    ) {
        UserSnapshot user = jdbc.sql("""
                SELECT id, email, password_hash, display_name,
                       created_at, updated_at, email_verified_at
                FROM users
                WHERE id = :id
                """)
                .param("id", userId)
                .query((resultSet, rowNum) -> new UserSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("email"),
                        resultSet.getString("password_hash"),
                        resultSet.getString("display_name"),
                        resultSet.getObject("created_at", OffsetDateTime.class),
                        resultSet.getObject("updated_at", OffsetDateTime.class),
                        resultSet.getObject(
                                "email_verified_at", OffsetDateTime.class
                        )
                ))
                .single();

        IdentitySnapshot identity = jdbc.sql("""
                SELECT id, user_id, provider, provider_subject, created_at
                FROM user_identities
                WHERE id = :id
                """)
                .param("id", identityId)
                .query((resultSet, rowNum) -> new IdentitySnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("user_id", UUID.class),
                        resultSet.getString("provider"),
                        resultSet.getString("provider_subject"),
                        resultSet.getObject("created_at", OffsetDateTime.class)
                ))
                .single();

        SessionSnapshot session = jdbc.sql("""
                SELECT id, user_id, created_at, expires_at,
                       revoked_at, last_used_at
                FROM auth_sessions
                WHERE id = :id
                """)
                .param("id", sessionId)
                .query((resultSet, rowNum) -> new SessionSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("user_id", UUID.class),
                        resultSet.getObject("created_at", OffsetDateTime.class),
                        resultSet.getObject("expires_at", OffsetDateTime.class),
                        resultSet.getObject("revoked_at", OffsetDateTime.class),
                        resultSet.getObject("last_used_at", OffsetDateTime.class)
                ))
                .single();

        RefreshTokenSnapshot refreshToken = jdbc.sql("""
                SELECT id, session_id, token_hash, created_at,
                       expires_at, consumed_at
                FROM auth_refresh_tokens
                WHERE id = :id
                """)
                .param("id", refreshTokenId)
                .query((resultSet, rowNum) -> new RefreshTokenSnapshot(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("session_id", UUID.class),
                        resultSet.getString("token_hash"),
                        resultSet.getObject("created_at", OffsetDateTime.class),
                        resultSet.getObject("expires_at", OffsetDateTime.class),
                        resultSet.getObject("consumed_at", OffsetDateTime.class)
                ))
                .single();

        VerificationTokenSnapshot verificationToken = jdbc.sql("""
                SELECT id, user_id, token_hash, created_at, expires_at,
                       consumed_at, invalidated_at
                FROM email_verification_tokens
                WHERE id = :id
                """)
                .param("id", verificationTokenId)
                .query((resultSet, rowNum) ->
                        new VerificationTokenSnapshot(
                                resultSet.getObject("id", UUID.class),
                                resultSet.getObject("user_id", UUID.class),
                                resultSet.getString("token_hash"),
                                resultSet.getObject(
                                        "created_at", OffsetDateTime.class
                                ),
                                resultSet.getObject(
                                        "expires_at", OffsetDateTime.class
                                ),
                                resultSet.getObject(
                                        "consumed_at", OffsetDateTime.class
                                ),
                                resultSet.getObject(
                                        "invalidated_at", OffsetDateTime.class
                                )
                        ))
                .single();

        return new UpgradeSnapshot(
                user,
                identity,
                session,
                refreshToken,
                verificationToken
        );
    }

    private record UpgradeSnapshot(
            UserSnapshot user,
            IdentitySnapshot identity,
            SessionSnapshot session,
            RefreshTokenSnapshot refreshToken,
            VerificationTokenSnapshot verificationToken
    ) {
    }

    private record UserSnapshot(
            UUID id,
            String email,
            String passwordHash,
            String displayName,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            OffsetDateTime emailVerifiedAt
    ) {
    }

    private record IdentitySnapshot(
            UUID id,
            UUID userId,
            String provider,
            String providerSubject,
            OffsetDateTime createdAt
    ) {
    }

    private record SessionSnapshot(
            UUID id,
            UUID userId,
            OffsetDateTime createdAt,
            OffsetDateTime expiresAt,
            OffsetDateTime revokedAt,
            OffsetDateTime lastUsedAt
    ) {
    }

    private record RefreshTokenSnapshot(
            UUID id,
            UUID sessionId,
            String tokenHash,
            OffsetDateTime createdAt,
            OffsetDateTime expiresAt,
            OffsetDateTime consumedAt
    ) {
    }

    private record VerificationTokenSnapshot(
            UUID id,
            UUID userId,
            String tokenHash,
            OffsetDateTime createdAt,
            OffsetDateTime expiresAt,
            OffsetDateTime consumedAt,
            OffsetDateTime invalidatedAt
    ) {
    }

    private static DataSource dataSource(
            PostgreSQLContainer<?> database
    ) {
        return new DriverManagerDataSource(
                database.getJdbcUrl(),
                database.getUsername(),
                database.getPassword()
        );
    }

    private static Flyway flyway(
            DataSource dataSource,
            MigrationVersion target
    ) {
        var configuration = Flyway.configure()
                .dataSource(dataSource);

        if (target != null) {
            configuration.target(target);
        }

        return configuration.load();
    }

    private static String allMessages(Throwable throwable) {
        StringBuilder messages = new StringBuilder();
        Throwable current = throwable;

        while (current != null) {
            if (current.getMessage() != null) {
                messages.append(current.getMessage()).append('\n');
            }
            current = current.getCause();
        }

        return messages.toString();
    }
}
