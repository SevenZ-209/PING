package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.OwnSocialProfile;
import com.ping.backend.service.model.VisibleSocialProfile;
import com.ping.backend.support.MutableClock;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(SocialProfileIntegrationTest.ClockConfiguration.class)
class SocialProfileIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant CREATED_AT =
            Instant.parse("2026-12-04T00:00:00.123456Z");
    private static final Instant NOW =
            Instant.parse("2026-12-04T01:00:00.987654321Z");
    private static final Instant EXPECTED_NOW =
            Instant.parse("2026-12-04T01:00:00.987654Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock socialProfileClock() {
            return new MutableClock(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private SocialProfileQueryService queryService;
    @Autowired
    private SocialProfileService profileService;
    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private MutableClock clock;
    @MockitoSpyBean
    private UserRepository userRepository;
    @MockitoSpyBean
    private UserProfileRepository userProfileRepository;
    @MockitoSpyBean
    private FriendshipRepository friendshipRepository;

    private final List<UUID> createdUserIds = new ArrayList<>();
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        clock.setInstant(NOW);
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void cleanup() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void ownProfileReturnsApprovedFieldsVisibilityAndRawCount() {
        UUID actorId = createUser(true, true, "Actor", "own_actor");
        UUID profiledFriend = createUser(
                true,
                true,
                "Profiled Friend",
                "own_profiled"
        );
        UUID profilelessFriend = createUser(
                true,
                false,
                "Profileless Friend",
                null
        );
        updateProfileFixture(
                actorId,
                "Own bio",
                "avatars/own",
                FriendListVisibility.PUBLIC
        );
        insertFriendship(actorId, profiledFriend);
        insertFriendship(actorId, profilelessFriend);

        OwnSocialProfile result = queryService.getOwnSocialProfile(actorId);

        assertThat(result.userId()).isEqualTo(actorId);
        assertThat(result.username()).isEqualTo("own_actor");
        assertThat(result.displayName()).isEqualTo("Actor");
        assertThat(result.bio()).isEqualTo("Own bio");
        assertThat(result.avatarObjectKey()).isEqualTo("avatars/own");
        assertThat(result.friendListVisibility())
                .isEqualTo(FriendListVisibility.PUBLIC);
        assertThat(result.friendCount()).isEqualTo(2);
    }

    @Test
    void visibleProfileHonorsProjectionAndFriendCountPrivacy() {
        UUID viewerId = createUser(true, true, "Viewer", "visible_viewer");
        UUID targetId = createUser(true, true, "Target", "visible_target");
        UUID memberId = createUser(true, true, "Member", "visible_member");
        UUID strangerId = createUser(
                true,
                true,
                "Stranger",
                "visible_stranger"
        );
        updateProfileFixture(
                targetId,
                "Target bio",
                "avatars/target",
                FriendListVisibility.PRIVATE
        );
        insertFriendship(viewerId, targetId);
        insertFriendship(targetId, memberId);
        insertBlock(viewerId, memberId);

        VisibleSocialProfile friendView = queryService
                .getVisibleSocialProfile(viewerId, targetId);
        VisibleSocialProfile strangerView = queryService
                .getVisibleSocialProfile(strangerId, targetId);
        VisibleSocialProfile selfView = queryService
                .getVisibleSocialProfile(targetId, targetId);

        assertThat(friendView).isEqualTo(new VisibleSocialProfile(
                targetId,
                "visible_target",
                "Target",
                "Target bio",
                "avatars/target",
                OptionalLong.of(1)
        ));
        assertThat(strangerView.friendCount()).isEmpty();
        assertThat(strangerView.username()).isEqualTo("visible_target");
        assertThat(selfView.friendCount()).isEqualTo(OptionalLong.of(2));
    }

    @Test
    void visibleProfileBothBlockDirectionsDenyWithSameFailure() {
        UUID viewerId = createUser(true, true, "Viewer", "block_viewer");
        UUID targetId = createUser(true, true, "Target", "block_target");
        insertBlock(viewerId, targetId);

        assertInaccessible(() ->
                queryService.getVisibleSocialProfile(viewerId, targetId)
        );

        deleteBlock(viewerId, targetId);
        insertBlock(targetId, viewerId);
        assertInaccessible(() ->
                queryService.getVisibleSocialProfile(viewerId, targetId)
        );
    }

    @Test
    void visibleProfileUnavailableTargetStatesUseUniformFailure() {
        UUID viewerId = createUser(true, true, "Viewer", "uniform_viewer");
        UUID unverifiedId = createUser(
                false,
                true,
                "Unverified",
                "uniform_unverified"
        );
        UUID nonOnboardedId = createUser(
                true,
                false,
                "Non-onboarded",
                null
        );

        assertInaccessible(() -> queryService.getVisibleSocialProfile(
                viewerId,
                UUID.randomUUID()
        ));
        assertInaccessible(() -> queryService.getVisibleSocialProfile(
                viewerId,
                unverifiedId
        ));
        assertInaccessible(() -> queryService.getVisibleSocialProfile(
                viewerId,
                nonOnboardedId
        ));
    }

    @Test
    void displayNameUpdatePersistsOnlyUserFieldsAndNoOpPreservesTimestamp() {
        UUID actorId = createUser(true, true, "Original", "display_actor");
        UserState userBefore = userState(actorId);
        ProfileState profileBefore = profileState(actorId);

        profileService.updateDisplayName(actorId, "  Nguyễn  An  ");

        UserState updated = userState(actorId);
        assertThat(updated.displayName()).isEqualTo("Nguyễn  An");
        assertThat(updated.updatedAt()).isEqualTo(EXPECTED_NOW);
        assertThat(updated.email()).isEqualTo(userBefore.email());
        assertThat(updated.passwordHash()).isEqualTo(userBefore.passwordHash());
        assertThat(updated.verifiedAt()).isEqualTo(userBefore.verifiedAt());
        assertThat(profileState(actorId)).isEqualTo(profileBefore);

        clock.setInstant(NOW.plusSeconds(60));
        profileService.updateDisplayName(actorId, "Nguyễn  An");
        assertThat(userState(actorId)).isEqualTo(updated);
    }

    @Test
    void bioUpdatePersistsOnlyProfileAndSupportsClearAndNoOp() {
        UUID actorId = createUser(true, true, "Actor", "bio_actor");
        UserState userBefore = userState(actorId);

        profileService.updateBio(actorId, "  Cà phê? 🚀  ");

        ProfileState populated = profileState(actorId);
        assertThat(populated.bio()).isEqualTo("  Cà phê? 🚀  ");
        assertThat(populated.username()).isEqualTo("bio_actor");
        assertThat(populated.updatedAt()).isEqualTo(EXPECTED_NOW);
        assertThat(userState(actorId)).isEqualTo(userBefore);

        clock.setInstant(NOW.plusSeconds(60));
        profileService.updateBio(actorId, "  Cà phê? 🚀  ");
        assertThat(profileState(actorId)).isEqualTo(populated);

        profileService.updateBio(actorId, " \u2003 ");
        assertThat(profileState(actorId).bio()).isNull();

        profileService.updateBio(actorId, "Restored bio");
        profileService.updateBio(actorId, null);
        ProfileState clearedByNull = profileState(actorId);
        assertThat(clearedByNull.bio()).isNull();
        profileService.updateBio(actorId, null);
        assertThat(profileState(actorId)).isEqualTo(clearedByNull);
    }

    @Test
    void invalidAndIneligibleMutationsLeaveDatabaseUnchanged() {
        UUID actorId = createUser(true, true, "Actor", "invalid_actor");
        UUID unverifiedId = createUser(
                false,
                true,
                "Unverified",
                "invalid_unverified"
        );
        UUID nonOnboardedId = createUser(
                true,
                false,
                "Non-onboarded",
                null
        );
        UserState userBefore = userState(actorId);
        ProfileState profileBefore = profileState(actorId);

        assertReason(
                () -> profileService.updateDisplayName(actorId, " "),
                SocialProfileFailureReason.INVALID_DISPLAY_NAME
        );
        assertReason(
                () -> profileService.updateBio(actorId, "🚀".repeat(161)),
                SocialProfileFailureReason.INVALID_BIO
        );
        assertReason(
                () -> profileService.updateDisplayName(
                        unverifiedId,
                        "Replacement"
                ),
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertReason(
                () -> profileService.updateBio(nonOnboardedId, "Bio"),
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );

        assertThat(userState(actorId)).isEqualTo(userBefore);
        assertThat(profileState(actorId)).isEqualTo(profileBefore);
    }

    @Test
    void runtimeTransactionsUseApprovedSettingsAndRejectWeakerReadCaller() {
        UUID actorId = createUser(true, true, "Actor", "protocol_actor");
        AtomicBoolean readOnly = new AtomicBoolean();
        AtomicReference<Integer> readIsolation = new AtomicReference<>();
        AtomicReference<String> databaseReadOnly = new AtomicReference<>();
        AtomicReference<String> databaseReadIsolation = new AtomicReference<>();
        doAnswer(invocation -> {
            readOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            readIsolation.set(TransactionSynchronizationManager
                    .getCurrentTransactionIsolationLevel());
            databaseReadOnly.set(currentSetting("transaction_read_only"));
            databaseReadIsolation.set(currentSetting("transaction_isolation"));
            return countActiveFriendships(actorId);
        }).when(friendshipRepository).countActiveForUser(actorId);

        queryService.getOwnSocialProfile(actorId);

        assertThat(readOnly).isTrue();
        assertThat(readIsolation).hasValue(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        assertThat(databaseReadOnly).hasValue("on");
        assertThat(databaseReadIsolation).hasValue("repeatable read");

        AtomicBoolean writeReadOnly = new AtomicBoolean(true);
        AtomicReference<Integer> writeIsolation = new AtomicReference<>();
        AtomicReference<String> databaseWriteIsolation = new AtomicReference<>();
        doAnswer(invocation -> {
            writeReadOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            writeIsolation.set(TransactionSynchronizationManager
                    .getCurrentTransactionIsolationLevel());
            databaseWriteIsolation.set(currentSetting("transaction_isolation"));
            return java.util.Optional.ofNullable(entityManager.find(
                    com.ping.backend.entity.UserProfile.class,
                    actorId,
                    LockModeType.PESSIMISTIC_WRITE
            ));
        }).when(userProfileRepository).findByIdForUpdate(actorId);

        profileService.updateBio(actorId, "Protocol bio");

        assertThat(writeReadOnly).isFalse();
        assertThat(writeIsolation).hasValue(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        assertThat(databaseWriteIsolation).hasValue("read committed");

        transactionTemplate.setReadOnly(true);
        transactionTemplate.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        assertThatThrownBy(() -> transactionTemplate.execute(status ->
                queryService.getOwnSocialProfile(actorId)
        )).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void flushedDisplayNameUpdateThenFailureRollsBackCompletely() {
        UUID actorId = createUser(true, true, "Original", "rollback_actor");
        UserState before = userState(actorId);
        RuntimeException failure = new RuntimeException("controlled failure");
        doAnswer(invocation -> {
            entityManager.flush();
            entityManager.clear();
            assertThat(userState(actorId).displayName())
                    .isEqualTo("Replacement");
            throw failure;
        }).when(userRepository).flush();

        assertThatThrownBy(() ->
                profileService.updateDisplayName(actorId, "Replacement")
        ).isSameAs(failure);

        assertThat(userState(actorId)).isEqualTo(before);
    }

    @Test
    void flushedBioUpdateThenFailureRollsBackCompletely() {
        UUID actorId = createUser(true, true, "Original", "bio_rollback_actor");
        updateProfileFixture(
                actorId,
                "Original bio",
                "avatars/original",
                FriendListVisibility.PUBLIC
        );
        UserState userBefore = userState(actorId);
        ProfileState profileBefore = profileState(actorId);
        RuntimeException failure = new RuntimeException("controlled failure");
        doAnswer(invocation -> {
            entityManager.flush();
            entityManager.clear();
            ProfileState flushed = profileState(actorId);
            assertThat(flushed.bio()).isEqualTo("Replacement bio");
            assertThat(flushed.updatedAt()).isEqualTo(EXPECTED_NOW);
            throw failure;
        }).when(userProfileRepository).flush();

        assertThatThrownBy(() ->
                profileService.updateBio(actorId, "Replacement bio")
        ).isSameAs(failure);

        assertThat(profileState(actorId)).isEqualTo(profileBefore);
        assertThat(userState(actorId)).isEqualTo(userBefore);
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username
    ) {
        UUID userId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    email_verified_at, created_at, updated_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :verifiedAt, :createdAt, :updatedAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "synthetic-password-hash")
                .param("displayName", displayName)
                .param(
                        "verifiedAt",
                        verified ? utc(CREATED_AT) : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .param("createdAt", utc(CREATED_AT))
                .param("updatedAt", utc(CREATED_AT))
                .update();
        if (onboarded) {
            jdbcClient.sql("""
                    INSERT INTO user_profiles (
                        user_id, username, created_at, updated_at
                    ) VALUES (
                        :userId, :username, :createdAt, :updatedAt
                    )
                    """)
                    .param("userId", userId)
                    .param("username", username)
                    .param("createdAt", utc(CREATED_AT))
                    .param("updatedAt", utc(CREATED_AT))
                    .update();
        }
        createdUserIds.add(userId);
        return userId;
    }

    private void insertFriendship(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);
        jdbcClient.sql("""
                INSERT INTO friendships (
                    id, user_low_id, user_high_id, created_at
                ) VALUES (
                    :id, :lowId, :highId, :createdAt
                )
                """)
                .param("id", UUID.randomUUID())
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .param("createdAt", utc(CREATED_AT))
                .update();
    }

    private void insertBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", utc(CREATED_AT))
                .update();
    }

    private void deleteBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                DELETE FROM user_blocks
                WHERE blocker_id = :blockerId AND blocked_id = :blockedId
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .update();
    }

    private void updateProfileFixture(
            UUID userId,
            String bio,
            String avatarObjectKey,
            FriendListVisibility visibility
    ) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET bio = :bio,
                    avatar_object_key = :avatarObjectKey,
                    friend_list_visibility = :visibility
                WHERE user_id = :userId
                """)
                .param("bio", bio)
                .param("avatarObjectKey", avatarObjectKey)
                .param("visibility", visibility.name())
                .param("userId", userId)
                .update();
    }

    private UserState userState(UUID userId) {
        return jdbcClient.sql("""
                SELECT display_name, email, password_hash,
                       email_verified_at, created_at, updated_at
                FROM users
                WHERE id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new UserState(
                        row.getString("display_name"),
                        row.getString("email"),
                        row.getString("password_hash"),
                        instant(row.getObject(
                                "email_verified_at",
                                OffsetDateTime.class
                        )),
                        instant(row.getObject(
                                "created_at",
                                OffsetDateTime.class
                        )),
                        instant(row.getObject(
                                "updated_at",
                                OffsetDateTime.class
                        ))
                ))
                .single();
    }

    private ProfileState profileState(UUID userId) {
        return jdbcClient.sql("""
                SELECT username, bio, avatar_object_key,
                       friend_list_visibility, created_at, updated_at
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new ProfileState(
                        row.getString("username"),
                        row.getString("bio"),
                        row.getString("avatar_object_key"),
                        row.getString("friend_list_visibility"),
                        instant(row.getObject(
                                "created_at",
                                OffsetDateTime.class
                        )),
                        instant(row.getObject(
                                "updated_at",
                                OffsetDateTime.class
                        ))
                ))
                .single();
    }

    private long countActiveFriendships(UUID userId) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM friendships
                WHERE ended_at IS NULL
                  AND (user_low_id = :userId OR user_high_id = :userId)
                """)
                .param("userId", userId)
                .query(Long.class)
                .single();
    }

    private String currentSetting(String settingName) {
        return jdbcClient.sql("SELECT current_setting(:settingName)")
                .param("settingName", settingName)
                .query(String.class)
                .single();
    }

    private void assertInaccessible(ThrowingCall operation) {
        assertReason(
                operation,
                SocialProfileFailureReason.PROFILE_NOT_ACCESSIBLE
        );
    }

    private void assertReason(
            ThrowingCall operation,
            SocialProfileFailureReason reason
    ) {
        assertThatThrownBy(operation::invoke)
                .isInstanceOfSatisfying(
                        SocialProfileException.class,
                        failure -> assertThat(failure.getReason())
                                .isEqualTo(reason)
                );
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private record UserState(
            String displayName,
            String email,
            String passwordHash,
            Instant verifiedAt,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    private record ProfileState(
            String username,
            String bio,
            String avatarObjectKey,
            String visibility,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
