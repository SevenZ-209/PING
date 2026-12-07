package com.ping.backend.controller;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.UserPair;
import com.ping.backend.service.EmailSender;
import com.ping.backend.service.JwtTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SocialProfileApiIntegrationTest {

    private static final String ONBOARDING_URL =
            "/api/v1/users/me/onboarding";
    private static final String OWN_PROFILE_URL =
            "/api/v1/users/me/profile";
    private static final OffsetDateTime FIXTURE_TIME = OffsetDateTime.of(
            2026,
            12,
            7,
            0,
            0,
            0,
            0,
            ZoneOffset.UTC
    );

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JwtTokenService jwtTokenService;

    @MockitoBean
    private EmailSender emailSender;

    private final List<UUID> createdUsers = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (UUID userId : createdUsers) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUsers.clear();
    }

    @Test
    void onboardingStatusCompletionAndSameUsernameRetryUseRealServices()
            throws Exception {
        UUID unverifiedId = createUser(
                false,
                false,
                "Unverified",
                null
        );
        UUID actorId = createUser(true, false, "Actor", null);

        getAs(ONBOARDING_URL, unverifiedId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completed").value(false));
        getAs(ONBOARDING_URL, actorId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completed").value(false));

        postAs(ONBOARDING_URL, actorId, """
                {"username":"  Minh.Anh_7  "}
                """)
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(content().string(""));

        assertThat(username(actorId)).isEqualTo("minh.anh_7");
        getAs(ONBOARDING_URL, actorId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completed").value(true));

        postAs(ONBOARDING_URL, actorId, """
                {"username":"MINH.ANH_7"}
                """)
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        assertThat(profileCount(actorId)).isOne();
    }

    @Test
    void onboardingEligibilityConflictAndDeletedActorUseApprovedErrors()
            throws Exception {
        UUID unverifiedId = createUser(
                false,
                false,
                "Unverified",
                null
        );
        UUID ownerId = createUser(true, true, "Owner", "shared_name");
        UUID contenderId = createUser(true, false, "Contender", null);

        postAs(ONBOARDING_URL, unverifiedId, "{\"username\":\"new_name\"}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        postAs(ONBOARDING_URL, contenderId,
                "{\"username\":\"SHARED_NAME\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("USERNAME_TAKEN"));
        assertThat(profileCount(unverifiedId)).isZero();
        assertThat(profileCount(contenderId)).isZero();

        String deletedToken = token(ownerId);
        deleteUser(ownerId);
        mockMvc.perform(get(ONBOARDING_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + deletedToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void ownProfileReturnsExactPublicProjectionAndRawFriendCount()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "profile_actor");
        UUID friendId = createUser(true, true, "Friend", "profile_friend");
        updateProfile(
                actorId,
                null,
                "avatars/private-key",
                FriendListVisibility.PRIVATE
        );
        insertFriendship(actorId, friendId);

        getAs(OWN_PROFILE_URL, actorId)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(6)))
                .andExpect(jsonPath("$.userId").value(actorId.toString()))
                .andExpect(jsonPath("$.username").value("profile_actor"))
                .andExpect(jsonPath("$.displayName").value("Actor"))
                .andExpect(jsonPath("$.bio").value((Object) null))
                .andExpect(jsonPath("$.friendListVisibility")
                        .value("PRIVATE"))
                .andExpect(jsonPath("$.friendCount").value(1))
                .andExpect(jsonPath("$.avatarObjectKey").doesNotExist())
                .andExpect(jsonPath("$.email").doesNotExist());
    }

    @Test
    void visibleProfileDistinguishesHiddenCountFromActualZero()
            throws Exception {
        UUID viewerId = createUser(true, true, "Viewer", "count_viewer");
        UUID targetId = createUser(true, true, "Target", "count_target");
        updateProfile(
                targetId,
                null,
                null,
                FriendListVisibility.PRIVATE
        );

        getAs(profileUrl(targetId), viewerId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.friendCount").value((Object) null))
                .andExpect(jsonPath("$.friendListVisibility").doesNotExist());

        getAs(profileUrl(targetId), targetId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(0));
    }

    @Test
    void privateProfileFieldsRemainVisibleButBilateralBlocksReturnUniform404()
            throws Exception {
        UUID viewerId = createUser(true, true, "Viewer", "block_viewer");
        UUID targetId = createUser(true, true, "Target", "block_target");
        updateProfile(
                targetId,
                "Public basic bio",
                null,
                FriendListVisibility.PRIVATE
        );

        getAs(profileUrl(targetId), viewerId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("block_target"))
                .andExpect(jsonPath("$.displayName").value("Target"))
                .andExpect(jsonPath("$.bio").value("Public basic bio"));

        insertBlock(viewerId, targetId);
        assertProfileNotAccessible(viewerId, targetId);
        deleteBlock(viewerId, targetId);
        insertBlock(targetId, viewerId);
        assertProfileNotAccessible(viewerId, targetId);
    }

    @Test
    void unavailableTargetsUseUniform404AndIneligibleViewerUses403()
            throws Exception {
        UUID viewerId = createUser(true, true, "Viewer", "uniform_viewer");
        UUID unverifiedId = createUser(
                false,
                true,
                "Unverified",
                "uniform_unverified"
        );

        assertProfileNotAccessible(viewerId, UUID.randomUUID());
        assertProfileNotAccessible(viewerId, unverifiedId);

        getAs(OWN_PROFILE_URL, unverifiedId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
    }

    @Test
    void displayNameAndBioMutationsPersistAndNoOpsReturn204()
            throws Exception {
        UUID actorId = createUser(true, true, "Original", "mutation_actor");

        patchAs(OWN_PROFILE_URL + "/display-name", actorId, """
                {"displayName":"  Nguyễn Minh Anh  "}
                """)
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        assertThat(displayName(actorId)).isEqualTo("Nguyễn Minh Anh");

        patchAs(OWN_PROFILE_URL + "/display-name", actorId, """
                {"displayName":"Nguyễn Minh Anh"}
                """).andExpect(status().isNoContent());

        patchAs(OWN_PROFILE_URL + "/bio", actorId, """
                {"bio":"Coffee and coding."}
                """).andExpect(status().isNoContent());
        assertThat(bio(actorId)).isEqualTo("Coffee and coding.");

        patchAs(OWN_PROFILE_URL + "/bio", actorId, """
                {"bio":"   "}
                """).andExpect(status().isNoContent());
        assertThat(bio(actorId)).isNull();

        patchAs(OWN_PROFILE_URL + "/bio", actorId, """
                {"bio":"Restored"}
                """).andExpect(status().isNoContent());
        patchAs(OWN_PROFILE_URL + "/bio", actorId, """
                {"bio":null}
                """).andExpect(status().isNoContent());
        assertThat(bio(actorId)).isNull();
    }

    @Test
    void rejectedProfileRequestsDoNotMutateDatabase() throws Exception {
        UUID actorId = createUser(true, true, "Original", "reject_actor");
        updateProfile(
                actorId,
                "Original bio",
                null,
                FriendListVisibility.PRIVATE
        );
        ProfileState before = profileState(actorId);

        patchAs(OWN_PROFILE_URL + "/display-name", actorId,
                "{\"displayName\":42}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        patchAs(OWN_PROFILE_URL + "/bio", actorId, "{}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        patchAs(
                OWN_PROFILE_URL + "/bio",
                actorId,
                "{\"bio\":\"" + "🚀".repeat(161) + "\"}"
        )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_BIO"));

        assertThat(profileState(actorId)).isEqualTo(before);
    }

    @Test
    void actualRouteUnsupportedContentTypeReturnsStandard415()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "media_actor");

        mockMvc.perform(patch(OWN_PROFILE_URL + "/bio")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("Bio"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"));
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
                        verified ? FIXTURE_TIME : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .param("createdAt", FIXTURE_TIME)
                .param("updatedAt", FIXTURE_TIME)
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
                    .param("createdAt", FIXTURE_TIME)
                    .param("updatedAt", FIXTURE_TIME)
                    .update();
        }
        createdUsers.add(userId);
        return userId;
    }

    private ResultActions getAs(String url, UUID actorId) throws Exception {
        return mockMvc.perform(get(url).header(
                HttpHeaders.AUTHORIZATION,
                "Bearer " + token(actorId)
        ));
    }

    private ResultActions postAs(String url, UUID actorId, String body)
            throws Exception {
        return mockMvc.perform(post(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(actorId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions patchAs(String url, UUID actorId, String body)
            throws Exception {
        return mockMvc.perform(patch(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(actorId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String token(UUID userId) {
        return jwtTokenService.generateAccessToken(userId).token();
    }

    private String profileUrl(UUID userId) {
        return "/api/v1/users/" + userId + "/profile";
    }

    private void assertProfileNotAccessible(UUID viewerId, UUID targetId)
            throws Exception {
        getAs(profileUrl(targetId), viewerId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code")
                        .value("PROFILE_NOT_ACCESSIBLE"));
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
                .param("createdAt", FIXTURE_TIME)
                .update();
    }

    private void insertBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", FIXTURE_TIME)
                .update();
    }

    private void deleteBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                DELETE FROM user_blocks
                WHERE blocker_id = :blockerId
                  AND blocked_id = :blockedId
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .update();
    }

    private void updateProfile(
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

    private void deleteUser(UUID userId) {
        jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                .param("userId", userId)
                .update();
        createdUsers.remove(userId);
    }

    private long profileCount(UUID userId) {
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM user_profiles WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(Long.class)
                .single();
    }

    private String username(UUID userId) {
        return jdbcClient.sql("""
                SELECT username FROM user_profiles WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(String.class)
                .single();
    }

    private String displayName(UUID userId) {
        return jdbcClient.sql("""
                SELECT display_name FROM users WHERE id = :userId
                """)
                .param("userId", userId)
                .query(String.class)
                .single();
    }

    private String bio(UUID userId) {
        return jdbcClient.sql("""
                SELECT bio FROM user_profiles WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    private ProfileState profileState(UUID userId) {
        return jdbcClient.sql("""
                SELECT u.display_name, p.bio
                FROM users u
                JOIN user_profiles p ON p.user_id = u.id
                WHERE u.id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new ProfileState(
                        row.getString("display_name"),
                        row.getString("bio")
                ))
                .single();
    }

    private record ProfileState(String displayName, String bio) {
    }
}
