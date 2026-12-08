package com.ping.backend.entity;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class FriendDomainPersistenceIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final UUID USER_A =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final UUID USER_B =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final UUID HIGH_BIT_LOW =
            UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff");

    private static final UUID HIGH_BIT_HIGH =
            UUID.fromString("80000000-0000-0000-0000-000000000000");

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    private static final Instant MUTATED_AT =
            Instant.parse("2026-01-01T00:01:00.654321Z");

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
    void userProfile_initialState_roundTripsWithSharedPrimaryKey() {
        createUser(USER_A);
        UserProfile profile = UserProfile.create(
                USER_A,
                "profile.user",
                CREATED_AT
        );

        UserProfile reloaded = inTransaction(() -> {
            entityManager.persist(profile);
            entityManager.flush();
            entityManager.clear();

            User user = entityManager.find(User.class, USER_A);
            UserProfile stored = entityManager.find(
                    UserProfile.class,
                    USER_A
            );

            assertThat(user).isNotNull();
            assertThat(stored).isNotNull();
            assertThat(stored).isNotSameAs(user);
            return stored;
        });

        assertThat(reloaded).isNotSameAs(profile);
        assertThat(reloaded.getUserId()).isEqualTo(USER_A);
        assertThat(reloaded.getUsername()).isEqualTo("profile.user");
        assertThat(reloaded.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.PRIVATE);
        assertThat(reloaded.getBio()).isNull();
        assertThat(reloaded.getAvatarObjectKey()).isNull();
        assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(CREATED_AT);

        jdbcClient.sql("""
                SELECT user_id, username, bio, avatar_object_key,
                       friend_list_visibility, created_at, updated_at
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", USER_A)
                .query((resultSet, rowNumber) -> {
                    assertThat(resultSet.getObject("user_id", UUID.class))
                            .isEqualTo(USER_A);
                    assertThat(resultSet.getString("username"))
                            .isEqualTo("profile.user");
                    assertThat(resultSet.getObject("bio")).isNull();
                    assertThat(resultSet.getObject("avatar_object_key"))
                            .isNull();
                    assertThat(resultSet.getString(
                            "friend_list_visibility"
                    )).isEqualTo("PRIVATE");
                    assertThat(toInstant(resultSet.getObject(
                            "created_at",
                            OffsetDateTime.class
                    ))).isEqualTo(CREATED_AT);
                    assertThat(toInstant(resultSet.getObject(
                            "updated_at",
                            OffsetDateTime.class
                    ))).isEqualTo(CREATED_AT);
                    return true;
                })
                .single();
    }

    @ParameterizedTest
    @EnumSource(FriendListVisibility.class)
    void userProfile_eachVisibility_persistsExactString(
            FriendListVisibility visibility
    ) {
        createUser(USER_A);
        String username = "visibility."
                + visibility.name().toLowerCase(Locale.ROOT);
        UserProfile profile = UserProfile.create(
                USER_A,
                username,
                CREATED_AT
        );

        UserProfile reloaded = inTransaction(() -> {
            entityManager.persist(profile);
            profile.updateFriendListVisibility(visibility, MUTATED_AT);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(UserProfile.class, USER_A);
        });

        assertThat(reloaded.getFriendListVisibility()).isEqualTo(visibility);
        assertThat(jdbcClient.sql("""
                SELECT friend_list_visibility
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", USER_A)
                .query(String.class)
                .single()).isEqualTo(visibility.name());
    }

    @Test
    void userProfile_managedMutations_roundTripUnicodeAndSqlNulls() {
        createUser(USER_A);
        UserProfile profile = UserProfile.create(
                USER_A,
                "profile.user",
                CREATED_AT
        );
        inTransaction(() -> {
            entityManager.persist(profile);
            entityManager.flush();
        });

        String bio = "🚀".repeat(160);
        String avatarObjectKey = "界".repeat(512);

        UserProfile mutated = inTransaction(() -> {
            UserProfile managed = entityManager.find(
                    UserProfile.class,
                    USER_A
            );
            managed.updateBio(bio, MUTATED_AT);
            managed.updateAvatarObjectKey(avatarObjectKey, MUTATED_AT);
            managed.updateFriendListVisibility(
                    FriendListVisibility.PUBLIC,
                    MUTATED_AT
            );
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(UserProfile.class, USER_A);
        });

        assertThat(mutated.getBio()).isEqualTo(bio);
        assertThat(mutated.getAvatarObjectKey()).isEqualTo(avatarObjectKey);
        assertThat(mutated.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.PUBLIC);
        assertThat(mutated.getUpdatedAt()).isEqualTo(MUTATED_AT);
        assertThat(mutated.getUserId()).isEqualTo(USER_A);
        assertThat(mutated.getUsername()).isEqualTo("profile.user");
        assertThat(mutated.getCreatedAt()).isEqualTo(CREATED_AT);

        Instant clearedAt = MUTATED_AT.plusSeconds(1);
        UserProfile cleared = inTransaction(() -> {
            UserProfile managed = entityManager.find(
                    UserProfile.class,
                    USER_A
            );
            managed.updateBio(null, clearedAt);
            managed.updateAvatarObjectKey(null, clearedAt);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(UserProfile.class, USER_A);
        });

        assertThat(cleared.getBio()).isNull();
        assertThat(cleared.getAvatarObjectKey()).isNull();
        assertThat(cleared.getUpdatedAt()).isEqualTo(clearedAt);
        assertThat(cleared.getUserId()).isEqualTo(USER_A);
        assertThat(cleared.getUsername()).isEqualTo("profile.user");
        assertThat(cleared.getCreatedAt()).isEqualTo(CREATED_AT);

        jdbcClient.sql("""
                SELECT bio, avatar_object_key, updated_at
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", USER_A)
                .query((resultSet, rowNumber) -> {
                    assertThat(resultSet.getObject("bio")).isNull();
                    assertThat(resultSet.getObject("avatar_object_key"))
                            .isNull();
                    assertThat(toInstant(resultSet.getObject(
                            "updated_at",
                            OffsetDateTime.class
                    ))).isEqualTo(clearedAt);
                    return true;
                })
                .single();
    }

    @Test
    void friendRequest_pending_roundTripsDirectionalIdentityAndNullResolution() {
        createUsers(USER_A, USER_B);
        UUID requestId =
                UUID.fromString("10000000-0000-0000-0000-000000000001");
        FriendRequest request = FriendRequest.create(
                requestId,
                USER_A,
                USER_B,
                CREATED_AT
        );

        FriendRequest reloaded = inTransaction(() -> {
            entityManager.persist(request);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(FriendRequest.class, requestId);
        });

        assertThat(reloaded).isNotSameAs(request);
        assertThat(reloaded.getId()).isEqualTo(requestId);
        assertThat(reloaded.getRequesterId()).isEqualTo(USER_A);
        assertThat(reloaded.getRecipientId()).isEqualTo(USER_B);
        assertThat(reloaded.getStatus())
                .isEqualTo(FriendRequestStatus.PENDING);
        assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(reloaded.getResolvedAt()).isNull();

        jdbcClient.sql("""
                SELECT status, resolved_at
                FROM friend_requests
                WHERE id = :id
                """)
                .param("id", requestId)
                .query((resultSet, rowNumber) -> {
                    assertThat(resultSet.getString("status"))
                            .isEqualTo("PENDING");
                    assertThat(resultSet.getObject("resolved_at")).isNull();
                    return true;
                })
                .single();
    }

    @ParameterizedTest
    @MethodSource("terminalRequestStates")
    void friendRequest_managedTransition_persistsExactTerminalState(
            FriendRequestStatus terminalStatus
    ) {
        createUsers(USER_A, USER_B);
        UUID requestId =
                UUID.fromString("10000000-0000-0000-0000-000000000001");
        FriendRequest request = FriendRequest.create(
                requestId,
                USER_A,
                USER_B,
                CREATED_AT
        );
        inTransaction(() -> {
            entityManager.persist(request);
            entityManager.flush();
        });

        FriendRequest reloaded = inTransaction(() -> {
            FriendRequest managed = entityManager.find(
                    FriendRequest.class,
                    requestId
            );
            transition(managed, terminalStatus, MUTATED_AT);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(FriendRequest.class, requestId);
        });

        assertThat(reloaded.getStatus()).isEqualTo(terminalStatus);
        assertThat(reloaded.getResolvedAt()).isEqualTo(MUTATED_AT);
        assertThat(reloaded.getId()).isEqualTo(requestId);
        assertThat(reloaded.getRequesterId()).isEqualTo(USER_A);
        assertThat(reloaded.getRecipientId()).isEqualTo(USER_B);
        assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(jdbcClient.sql("""
                SELECT status
                FROM friend_requests
                WHERE id = :id
                """)
                .param("id", requestId)
                .query(String.class)
                .single()).isEqualTo(terminalStatus.name());

        assertThatThrownBy(() -> reloaded.accept(MUTATED_AT.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Friend request is already resolved");
    }

    @Test
    void friendRequest_historicalAndNewPendingRows_coexistAfterExplicitFlush() {
        createUsers(USER_A, USER_B);
        UUID historicalId =
                UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID pendingId =
                UUID.fromString("10000000-0000-0000-0000-000000000002");

        inTransaction(() -> {
            FriendRequest historical = FriendRequest.create(
                    historicalId,
                    USER_A,
                    USER_B,
                    CREATED_AT
            );
            entityManager.persist(historical);
            entityManager.flush();

            historical.decline(MUTATED_AT);
            entityManager.flush();

            entityManager.persist(FriendRequest.create(
                    pendingId,
                    USER_A,
                    USER_B,
                    MUTATED_AT.plusSeconds(1)
            ));
            entityManager.flush();
            entityManager.clear();

            assertThat(entityManager.find(
                    FriendRequest.class,
                    historicalId
            ).getStatus()).isEqualTo(FriendRequestStatus.DECLINED);
            assertThat(entityManager.find(
                    FriendRequest.class,
                    pendingId
            ).getStatus()).isEqualTo(FriendRequestStatus.PENDING);
        });

        assertThat(jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friend_requests
                WHERE requester_id = :requesterId
                  AND recipient_id = :recipientId
                """)
                .param("requesterId", USER_A)
                .param("recipientId", USER_B)
                .query(Long.class)
                .single()).isEqualTo(2L);
    }

    @Test
    void friendship_reversedHighBitInput_roundTripsCanonicalActivePair() {
        createUsers(HIGH_BIT_LOW, HIGH_BIT_HIGH);
        UUID friendshipId =
                UUID.fromString("20000000-0000-0000-0000-000000000001");
        Friendship friendship = Friendship.create(
                friendshipId,
                HIGH_BIT_HIGH,
                HIGH_BIT_LOW,
                CREATED_AT
        );

        Friendship reloaded = inTransaction(() -> {
            entityManager.persist(friendship);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(Friendship.class, friendshipId);
        });

        assertThat(reloaded.getId()).isEqualTo(friendshipId);
        assertThat(reloaded.getUserLowId()).isEqualTo(HIGH_BIT_LOW);
        assertThat(reloaded.getUserHighId()).isEqualTo(HIGH_BIT_HIGH);
        assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(reloaded.isActive()).isTrue();
        assertThat(reloaded.getEndedAt()).isNull();
        assertThat(reloaded.getEndedBy()).isNull();
        assertThat(reloaded.getEndReason()).isNull();

        jdbcClient.sql("""
                SELECT user_low_id, user_high_id,
                       ended_at, ended_by, end_reason
                FROM friendships
                WHERE id = :id
                """)
                .param("id", friendshipId)
                .query((resultSet, rowNumber) -> {
                    assertThat(resultSet.getObject(
                            "user_low_id",
                            UUID.class
                    )).isEqualTo(HIGH_BIT_LOW);
                    assertThat(resultSet.getObject(
                            "user_high_id",
                            UUID.class
                    )).isEqualTo(HIGH_BIT_HIGH);
                    assertThat(resultSet.getObject("ended_at")).isNull();
                    assertThat(resultSet.getObject("ended_by")).isNull();
                    assertThat(resultSet.getObject("end_reason")).isNull();
                    return true;
                })
                .single();
    }

    @ParameterizedTest
    @MethodSource("friendshipEndings")
    void friendship_managedEnding_persistsExactHistoricalMetadata(
            UUID endedBy,
            FriendshipEndReason reason
    ) {
        createUsers(USER_A, USER_B);
        UUID friendshipId =
                UUID.fromString("20000000-0000-0000-0000-000000000001");
        Friendship friendship = Friendship.create(
                friendshipId,
                USER_B,
                USER_A,
                CREATED_AT
        );
        inTransaction(() -> {
            entityManager.persist(friendship);
            entityManager.flush();
        });

        Friendship reloaded = inTransaction(() -> {
            Friendship managed = entityManager.find(
                    Friendship.class,
                    friendshipId
            );
            managed.end(endedBy, reason, MUTATED_AT);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(Friendship.class, friendshipId);
        });

        assertThat(reloaded.isActive()).isFalse();
        assertThat(reloaded.getEndedAt()).isEqualTo(MUTATED_AT);
        assertThat(reloaded.getEndedBy()).isEqualTo(endedBy);
        assertThat(reloaded.getEndReason()).isEqualTo(reason);
        assertThat(reloaded.getId()).isEqualTo(friendshipId);
        assertThat(reloaded.getUserLowId()).isEqualTo(USER_A);
        assertThat(reloaded.getUserHighId()).isEqualTo(USER_B);
        assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(jdbcClient.sql("""
                SELECT end_reason
                FROM friendships
                WHERE id = :id
                """)
                .param("id", friendshipId)
                .query(String.class)
                .single()).isEqualTo(reason.name());

        assertThatThrownBy(() -> reloaded.end(
                endedBy,
                reason,
                MUTATED_AT.plusSeconds(1)
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Friendship is already ended");
    }

    @Test
    void friendship_refriending_persistsNewLifecycleAfterEndingFlush() {
        createUsers(USER_A, USER_B);
        UUID historicalId =
                UUID.fromString("20000000-0000-0000-0000-000000000001");
        UUID activeId =
                UUID.fromString("20000000-0000-0000-0000-000000000002");

        inTransaction(() -> {
            Friendship historical = Friendship.create(
                    historicalId,
                    USER_A,
                    USER_B,
                    CREATED_AT
            );
            entityManager.persist(historical);
            entityManager.flush();

            historical.end(
                    USER_A,
                    FriendshipEndReason.UNFRIENDED,
                    MUTATED_AT
            );
            entityManager.flush();

            entityManager.persist(Friendship.create(
                    activeId,
                    USER_B,
                    USER_A,
                    MUTATED_AT.plusSeconds(1)
            ));
            entityManager.flush();
            entityManager.clear();

            Friendship storedHistorical = entityManager.find(
                    Friendship.class,
                    historicalId
            );
            Friendship storedActive = entityManager.find(
                    Friendship.class,
                    activeId
            );
            assertThat(storedHistorical.isActive()).isFalse();
            assertThat(storedHistorical.getEndReason())
                    .isEqualTo(FriendshipEndReason.UNFRIENDED);
            assertThat(storedActive.isActive()).isTrue();
            assertThat(storedActive.getUserLowId()).isEqualTo(USER_A);
            assertThat(storedActive.getUserHighId()).isEqualTo(USER_B);
        });

        assertThat(jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                """)
                .param("lowId", USER_A)
                .param("highId", USER_B)
                .query(Long.class)
                .single()).isEqualTo(2L);
    }

    @Test
    void userBlock_directionalEmbeddedId_roundTripsAndSupportsEqualLookupKey() {
        createUsers(USER_A, USER_B);
        UserBlock block = UserBlock.create(USER_A, USER_B, CREATED_AT);

        UserBlock reloaded = inTransaction(() -> {
            entityManager.persist(block);
            entityManager.flush();
            entityManager.clear();
            return entityManager.find(
                    UserBlock.class,
                    new UserBlockId(USER_A, USER_B)
            );
        });

        assertThat(reloaded).isNotSameAs(block);
        assertThat(reloaded.getId())
                .isEqualTo(new UserBlockId(USER_A, USER_B));
        assertThat(reloaded.getId().getBlockerId()).isEqualTo(USER_A);
        assertThat(reloaded.getId().getBlockedId()).isEqualTo(USER_B);
        assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);

        jdbcClient.sql("""
                SELECT blocker_id, blocked_id, created_at
                FROM user_blocks
                WHERE blocker_id = :blockerId
                  AND blocked_id = :blockedId
                """)
                .param("blockerId", USER_A)
                .param("blockedId", USER_B)
                .query((resultSet, rowNumber) -> {
                    assertThat(resultSet.getObject(
                            "blocker_id",
                            UUID.class
                    )).isEqualTo(USER_A);
                    assertThat(resultSet.getObject(
                            "blocked_id",
                            UUID.class
                    )).isEqualTo(USER_B);
                    assertThat(toInstant(resultSet.getObject(
                            "created_at",
                            OffsetDateTime.class
                    ))).isEqualTo(CREATED_AT);
                    return true;
                })
                .single();
    }

    @Test
    void userBlock_mutualRows_deleteAndRecreateOnlyOneDirection() {
        createUsers(USER_A, USER_B);
        UserBlockId forwardId = new UserBlockId(USER_A, USER_B);
        UserBlockId reverseId = new UserBlockId(USER_B, USER_A);

        inTransaction(() -> {
            entityManager.persist(UserBlock.create(
                    USER_A,
                    USER_B,
                    CREATED_AT
            ));
            entityManager.persist(UserBlock.create(
                    USER_B,
                    USER_A,
                    MUTATED_AT
            ));
            entityManager.flush();
        });

        inTransaction(() -> {
            UserBlock forward = entityManager.find(
                    UserBlock.class,
                    forwardId
            );
            entityManager.remove(forward);
            entityManager.flush();
            entityManager.clear();
            assertThat(entityManager.find(UserBlock.class, forwardId))
                    .isNull();
            assertThat(entityManager.find(UserBlock.class, reverseId))
                    .isNotNull();
        });

        assertThat(blockCount(USER_A, USER_B)).isZero();
        assertThat(blockCount(USER_B, USER_A)).isEqualTo(1L);

        inTransaction(() -> {
            entityManager.persist(UserBlock.create(
                    USER_A,
                    USER_B,
                    MUTATED_AT.plusSeconds(1)
            ));
            entityManager.flush();
            entityManager.clear();
            UserBlock recreatedForward = entityManager.find(
                    UserBlock.class,
                    forwardId
            );
            UserBlock retainedReverse = entityManager.find(
                    UserBlock.class,
                    reverseId
            );
            assertThat(recreatedForward).isNotNull();
            assertThat(recreatedForward.getCreatedAt())
                    .isEqualTo(MUTATED_AT.plusSeconds(1));
            assertThat(retainedReverse).isNotNull();
            assertThat(retainedReverse.getCreatedAt())
                    .isEqualTo(MUTATED_AT);
        });

        assertThat(blockCount(USER_A, USER_B)).isEqualTo(1L);
        assertThat(blockCount(USER_B, USER_A)).isEqualTo(1L);
    }

    static Stream<Arguments> terminalRequestStates() {
        return Stream.of(
                Arguments.of(FriendRequestStatus.ACCEPTED),
                Arguments.of(FriendRequestStatus.DECLINED),
                Arguments.of(FriendRequestStatus.CANCELLED),
                Arguments.of(FriendRequestStatus.BLOCKED)
        );
    }

    static Stream<Arguments> friendshipEndings() {
        return Stream.of(
                Arguments.of(USER_A, FriendshipEndReason.UNFRIENDED),
                Arguments.of(USER_B, FriendshipEndReason.BLOCKED)
        );
    }

    private void createUsers(UUID... userIds) {
        for (UUID userId : userIds) {
            createUser(userId);
        }
    }

    private void createUser(UUID userId) {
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
                .param("createdAt", CREATED_AT.atOffset(ZoneOffset.UTC))
                .param("updatedAt", CREATED_AT.atOffset(ZoneOffset.UTC))
                .param("verifiedAt", CREATED_AT.atOffset(ZoneOffset.UTC))
                .update();
        createdUserIds.add(userId);
    }

    private void transition(
            FriendRequest request,
            FriendRequestStatus status,
            Instant now
    ) {
        switch (status) {
            case ACCEPTED -> request.accept(now);
            case DECLINED -> request.decline(now);
            case CANCELLED -> request.cancel(now);
            case BLOCKED -> request.markBlocked(now);
            case PENDING -> throw new IllegalArgumentException(
                    "PENDING is not a terminal status"
            );
        }
    }

    private Long blockCount(UUID blockerId, UUID blockedId) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM user_blocks
                WHERE blocker_id = :blockerId
                  AND blocked_id = :blockedId
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .query(Long.class)
                .single();
    }

    private <T> T inTransaction(Supplier<T> operation) {
        return transactionTemplate.execute(status -> operation.get());
    }

    private void inTransaction(Runnable operation) {
        transactionTemplate.executeWithoutResult(status -> operation.run());
    }

    private static Instant toInstant(OffsetDateTime value) {
        return value.toInstant();
    }
}
