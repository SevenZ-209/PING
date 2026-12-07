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
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class FriendManagementApiIntegrationTest {

    private static final String USERS_URL = "/api/v1/users";
    private static final OffsetDateTime FIXTURE_TIME = OffsetDateTime.of(
            2026,
            12,
            7,
            6,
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
    void friendListsAndVisibilityEnforceMatrixBlocksAndPaginationEndToEnd()
            throws Exception {
        UUID ownerId = createUser(true, true, "Owner User", "list_owner");
        UUID friendOneId = createUser(true, true, "Friend One", "friend_one");
        UUID friendTwoId = createUser(true, true, "Friend Two", "friend_two");
        UUID friendThreeId = createUser(
                true,
                true,
                "Friend Three",
                "friend_three"
        );
        UUID blockedMemberId = createUser(
                true,
                true,
                "Blocked Member",
                "blocked_member"
        );
        UUID strangerId = createUser(
                true,
                true,
                "Stranger Viewer",
                "list_stranger"
        );
        setAvatar(friendThreeId, "avatars/private-key");

        insertFriendship(ownerId, friendOneId, FIXTURE_TIME);
        insertFriendship(ownerId, friendTwoId, FIXTURE_TIME.plusSeconds(10));
        insertFriendship(ownerId, friendThreeId, FIXTURE_TIME.plusSeconds(20));
        insertFriendship(
                ownerId,
                blockedMemberId,
                FIXTURE_TIME.plusSeconds(30)
        );
        insertBlock(strangerId, blockedMemberId);

        getAs(USERS_URL + "/me/friends", ownerId)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.items.length()").value(4))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(blockedMemberId.toString()))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(friendThreeId.toString()))
                .andExpect(jsonPath("$.items[1].username")
                        .value("friend_three"))
                .andExpect(jsonPath("$.items[1].displayName")
                        .value("Friend Three"))
                .andExpect(jsonPath("$.items[1].avatarObjectKey")
                        .doesNotExist());

        getAs(USERS_URL + "/" + ownerId + "/friends", friendOneId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code")
                        .value("FRIEND_LIST_NOT_ACCESSIBLE"));
        getAs(USERS_URL + "/" + ownerId + "/friends", strangerId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code")
                        .value("FRIEND_LIST_NOT_ACCESSIBLE"));

        patchVisibility(ownerId, "{\"visibility\":\"FRIENDS_ONLY\"}")
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(content().string(""));
        assertThat(visibility(ownerId))
                .isEqualTo(FriendListVisibility.FRIENDS_ONLY);

        getAs(USERS_URL + "/" + ownerId + "/friends", friendOneId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(4));
        getAs(USERS_URL + "/" + ownerId + "/friends", strangerId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code")
                        .value("FRIEND_LIST_NOT_ACCESSIBLE"));

        patchVisibility(ownerId, "{\"visibility\":\"PUBLIC\"}")
                .andExpect(status().isNoContent());
        assertThat(visibility(ownerId)).isEqualTo(FriendListVisibility.PUBLIC);

        mockMvc.perform(get(USERS_URL + "/" + ownerId + "/friends")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(strangerId))
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(friendThreeId.toString()))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(friendTwoId.toString()));

        mockMvc.perform(get(USERS_URL + "/" + ownerId + "/friends")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(strangerId))
                        .param("page", "1")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(friendOneId.toString()));

        insertBlock(ownerId, strangerId);
        getAs(USERS_URL + "/" + ownerId + "/friends", strangerId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code")
                        .value("FRIEND_LIST_NOT_ACCESSIBLE"));
    }

    @Test
    void unfriendEndsFriendshipPreservesHistoryAndRetainsProtectiveEligibility()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "unf_actor");
        UUID friendId = createUser(true, true, "Friend", "unf_friend");
        insertFriendship(actorId, friendId, FIXTURE_TIME);

        clearVerificationAndProfile(actorId);

        deleteAs(USERS_URL + "/me/friends/" + friendId, actorId)
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(content().string(""));

        FriendshipState ended = friendshipState(actorId, friendId);
        assertThat(ended.totalCount()).isEqualTo(1);
        assertThat(ended.activeCount()).isZero();
        assertThat(ended.endReason()).isEqualTo("UNFRIENDED");
        assertThat(ended.endedAt()).isNotNull();

        deleteAs(USERS_URL + "/me/friends/" + friendId, actorId)
                .andExpect(status().isNoContent());
        assertThat(friendshipState(actorId, friendId).endedAt())
                .isEqualTo(ended.endedAt());

        getAs(USERS_URL + "/me/friends", friendId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void blockAndUnblockEnforcePrivacyTerminationDirectionalityAndNoRestoration()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "blk_actor");
        UUID friendTargetId = createUser(
                true,
                true,
                "Friend Target",
                "blk_friend_target"
        );
        UUID requestTargetId = createUser(
                true,
                true,
                "Request Target",
                "blk_req_target"
        );
        patchVisibility(friendTargetId, "{\"visibility\":\"PUBLIC\"}")
                .andExpect(status().isNoContent());

        insertFriendship(actorId, friendTargetId, FIXTURE_TIME);
        UUID pendingRequestId = insertPendingRequest(actorId, requestTargetId);
        insertBlock(friendTargetId, actorId);

        putEmptyAs(USERS_URL + "/me/blocked-users/" + friendTargetId, actorId)
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(content().string(""));

        putEmptyAs(USERS_URL + "/me/blocked-users/" + requestTargetId, actorId)
                .andExpect(status().isNoContent());

        FriendshipState ended = friendshipState(actorId, friendTargetId);
        assertThat(ended.activeCount()).isZero();
        assertThat(ended.endReason()).isEqualTo("BLOCKED");
        assertThat(requestStatus(pendingRequestId)).isEqualTo("BLOCKED");

        putEmptyAs(USERS_URL + "/me/blocked-users/" + friendTargetId, actorId)
                .andExpect(status().isNoContent());

        getAs(USERS_URL + "/me/blocked-users", actorId)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(jsonPath("$.items.length()").value(2));

        getAs(USERS_URL + "/search?q=blk_friend_target", actorId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        getAs(USERS_URL + "/" + friendTargetId + "/profile", actorId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROFILE_NOT_ACCESSIBLE"));
        getAs(USERS_URL + "/" + friendTargetId + "/friends", actorId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code")
                        .value("FRIEND_LIST_NOT_ACCESSIBLE"));
        getAs("/api/v1/friend-requests/outgoing", actorId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        deleteAs(USERS_URL + "/me/blocked-users/" + friendTargetId, actorId)
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(content().string(""));
        deleteAs(USERS_URL + "/me/blocked-users/" + requestTargetId, actorId)
                .andExpect(status().isNoContent());
        deleteAs(USERS_URL + "/me/blocked-users/" + friendTargetId, actorId)
                .andExpect(status().isNoContent());

        assertThat(blockExists(actorId, friendTargetId)).isFalse();
        assertThat(blockExists(friendTargetId, actorId)).isTrue();
        assertThat(friendshipState(actorId, friendTargetId).activeCount())
                .isZero();
        assertThat(requestStatus(pendingRequestId)).isEqualTo("BLOCKED");

        getAs(USERS_URL + "/me/blocked-users", actorId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        getAs(USERS_URL + "/me/blocked-users", friendTargetId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(actorId.toString()));
    }

    @Test
    void profilelessBlockedUsersAndProtectiveEligibilityArePreserved()
            throws Exception {
        UUID ineligibleActorId = createUser(
                false,
                false,
                "Ineligible Actor",
                null
        );
        UUID profilelessTargetId = createUser(
                true,
                false,
                "Profileless Display",
                null
        );

        putEmptyAs(
                USERS_URL + "/me/blocked-users/" + profilelessTargetId,
                ineligibleActorId
        )
                .andExpect(status().isNoContent());

        getAs(USERS_URL + "/me/blocked-users", ineligibleActorId)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(profilelessTargetId.toString()))
                .andExpect(jsonPath("$.items[0].username")
                        .value((Object) null))
                .andExpect(jsonPath("$.items[0].displayName")
                        .value("Profileless Display"));

        deleteAs(
                USERS_URL + "/me/blocked-users/" + profilelessTargetId,
                ineligibleActorId
        )
                .andExpect(status().isNoContent());
    }

    @Test
    void securityValidationAndErrorContractsDoNotMutateDatabase()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "sec_actor");
        UUID nonOnboardedId = createUser(true, false, "NoProfile", null);
        VisibilityState before = visibilityState(actorId);

        mockMvc.perform(get(USERS_URL + "/me/friends"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
                        startsWith("Bearer")))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        getAs(USERS_URL + "/me/friends", nonOnboardedId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        getAs(USERS_URL + "/" + actorId + "/friends", nonOnboardedId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        patchVisibility(nonOnboardedId, "{\"visibility\":\"PUBLIC\"}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        deleteAs(USERS_URL + "/me/friends/" + actorId, actorId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SELF_TARGET"));
        putEmptyAs(USERS_URL + "/me/blocked-users/" + actorId, actorId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SELF_TARGET"));
        deleteAs(USERS_URL + "/me/blocked-users/" + actorId, actorId)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SELF_TARGET"));

        putEmptyAs(
                USERS_URL + "/me/blocked-users/" + UUID.randomUUID(),
                actorId
        )
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TARGET_UNAVAILABLE"));

        patchVisibility(actorId, "{\"visibility\":0}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        patchVisibility(actorId, "{\"visibility\":\"public\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        patchVisibility(
                actorId,
                "{\"visibility\":\"PUBLIC\",\"actorId\":\"" + nonOnboardedId
                        + "\"}"
        )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(visibilityState(actorId)).isEqualTo(before);

        String deletedToken = token(nonOnboardedId);
        deleteUser(nonOnboardedId);
        mockMvc.perform(get(USERS_URL + "/me/blocked-users")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + deletedToken))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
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
        createdUsers.add(userId);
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
        return userId;
    }

    private void setAvatar(UUID userId, String avatarObjectKey) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET avatar_object_key = :avatarObjectKey
                WHERE user_id = :userId
                """)
                .param("avatarObjectKey", avatarObjectKey)
                .param("userId", userId)
                .update();
    }

    private void clearVerificationAndProfile(UUID userId) {
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :userId")
                .param("userId", userId)
                .update();
        jdbcClient.sql(
                "UPDATE users SET email_verified_at = NULL WHERE id = :userId"
        ).param("userId", userId).update();
    }

    private void deleteUser(UUID userId) {
        jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                .param("userId", userId)
                .update();
        createdUsers.remove(userId);
    }

    private void insertFriendship(
            UUID firstId,
            UUID secondId,
            OffsetDateTime createdAt
    ) {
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
                .param("createdAt", createdAt)
                .update();
    }

    private UUID insertPendingRequest(UUID requesterId, UUID recipientId) {
        UUID requestId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id, status,
                    created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId, 'PENDING',
                    :createdAt, NULL
                )
                """)
                .param("id", requestId)
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("createdAt", FIXTURE_TIME)
                .update();
        return requestId;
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

    private FriendListVisibility visibility(UUID userId) {
        return FriendListVisibility.valueOf(
                jdbcClient.sql("""
                        SELECT friend_list_visibility
                        FROM user_profiles
                        WHERE user_id = :userId
                        """)
                        .param("userId", userId)
                        .query(String.class)
                        .single()
        );
    }

    private VisibilityState visibilityState(UUID userId) {
        return jdbcClient.sql("""
                SELECT friend_list_visibility, updated_at
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new VisibilityState(
                        row.getString("friend_list_visibility"),
                        row.getObject("updated_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .single();
    }

    private FriendshipState friendshipState(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);
        return jdbcClient.sql("""
                SELECT COUNT(*) AS total_count,
                       COUNT(*) FILTER (WHERE ended_at IS NULL)
                           AS active_count,
                       MAX(end_reason) AS end_reason,
                       MAX(ended_at) AS ended_at
                FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query((row, rowNumber) -> {
                    OffsetDateTime endedAt = row.getObject(
                            "ended_at",
                            OffsetDateTime.class
                    );
                    return new FriendshipState(
                            row.getLong("total_count"),
                            row.getLong("active_count"),
                            row.getString("end_reason"),
                            endedAt == null ? null : endedAt.toInstant()
                    );
                })
                .single();
    }

    private String requestStatus(UUID requestId) {
        return jdbcClient.sql(
                "SELECT status FROM friend_requests WHERE id = :requestId"
        ).param("requestId", requestId).query(String.class).single();
    }

    private boolean blockExists(UUID blockerId, UUID blockedId) {
        return jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM user_blocks
                    WHERE blocker_id = :blockerId
                      AND blocked_id = :blockedId
                )
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .query(Boolean.class)
                .single();
    }

    private ResultActions getAs(String url, UUID actorId) throws Exception {
        return mockMvc.perform(get(url).header(
                HttpHeaders.AUTHORIZATION,
                "Bearer " + token(actorId)
        ));
    }

    private ResultActions putEmptyAs(String url, UUID actorId)
            throws Exception {
        return mockMvc.perform(put(url).header(
                HttpHeaders.AUTHORIZATION,
                "Bearer " + token(actorId)
        ));
    }

    private ResultActions deleteAs(String url, UUID actorId)
            throws Exception {
        return mockMvc.perform(delete(url).header(
                HttpHeaders.AUTHORIZATION,
                "Bearer " + token(actorId)
        ));
    }

    private ResultActions patchVisibility(UUID actorId, String body)
            throws Exception {
        return mockMvc.perform(patch(USERS_URL + "/me/friend-list-visibility")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(actorId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String token(UUID userId) {
        return jwtTokenService.generateAccessToken(userId).token();
    }

    private record VisibilityState(String visibility, Instant updatedAt) {
    }

    private record FriendshipState(
            long totalCount,
            long activeCount,
            String endReason,
            Instant endedAt
    ) {
    }
}
