package com.ping.backend.controller;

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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Types;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class FriendRequestApiIntegrationTest {

    private static final String BASE_URL = "/api/v1/friend-requests";
    private static final OffsetDateTime FIXTURE_TIME = OffsetDateTime.of(
            2026,
            12,
            7,
            5,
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

    @Autowired
    private ObjectMapper objectMapper;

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
    void sendReadAndAcceptLifecyclePersistsAndUpdatesListsEndToEnd()
            throws Exception {
        UUID senderId = createUser(true, true, "Sender Name", "req_sender");
        UUID recipientId = createUser(
                true,
                true,
                "Recipient Name",
                "req_recipient"
        );
        UUID thirdPartyId = createUser(
                true,
                true,
                "Third Party",
                "req_third"
        );
        setAvatar(senderId, "avatars/sender-key");
        setAvatar(recipientId, "avatars/recipient-key");

        MvcResult created = postJsonAs(
                BASE_URL,
                senderId,
                "{\"recipientId\":\"" + recipientId + "\"}"
        )
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(1)))
                .andReturn();

        JsonNode createdJson = objectMapper.readTree(
                created.getResponse().getContentAsString()
        );
        UUID requestId = UUID.fromString(createdJson.get("requestId").asString());
        assertThat(requestStatus(requestId)).isEqualTo("PENDING");

        getAs(BASE_URL + "/outgoing", senderId)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(5)))
                .andExpect(jsonPath("$.items[0].requestId")
                        .value(requestId.toString()))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(recipientId.toString()))
                .andExpect(jsonPath("$.items[0].username")
                        .value("req_recipient"))
                .andExpect(jsonPath("$.items[0].displayName")
                        .value("Recipient Name"))
                .andExpect(jsonPath("$.items[0].createdAt").isString())
                .andExpect(jsonPath("$.items[0].avatarObjectKey")
                        .doesNotExist())
                .andExpect(jsonPath("$.items[0].email").doesNotExist());

        getAs(BASE_URL + "/incoming", recipientId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].requestId")
                        .value(requestId.toString()))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(senderId.toString()))
                .andExpect(jsonPath("$.items[0].username")
                        .value("req_sender"))
                .andExpect(jsonPath("$.items[0].displayName")
                        .value("Sender Name"));

        getAs(BASE_URL + "/incoming", thirdPartyId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        getAs(BASE_URL + "/outgoing", thirdPartyId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        postEmptyAs(BASE_URL + "/" + requestId + "/accept", recipientId)
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(content().string(""));

        assertThat(requestStatus(requestId)).isEqualTo("ACCEPTED");
        assertThat(activeFriendshipCount(senderId, recipientId)).isOne();

        getAs(BASE_URL + "/outgoing", senderId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        getAs(BASE_URL + "/incoming", recipientId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        postEmptyAs(BASE_URL + "/" + requestId + "/accept", recipientId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_PENDING"));
    }

    @Test
    void declineEnforcesCooldownAndPreservesProtectiveEligibility()
            throws Exception {
        UUID senderId = createUser(true, true, "Sender", "dec_sender");
        UUID recipientId = createUser(
                true,
                true,
                "Recipient",
                "dec_recipient"
        );
        UUID requestId = sendAndReturnId(senderId, recipientId);

        clearEmailVerification(recipientId);

        postEmptyAs(BASE_URL + "/" + requestId + "/decline", recipientId)
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(content().string(""));

        assertThat(requestStatus(requestId)).isEqualTo("DECLINED");
        getAs(BASE_URL + "/outgoing", senderId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        restoreEmailVerification(recipientId);

        postJsonAs(
                BASE_URL,
                senderId,
                "{\"recipientId\":\"" + recipientId + "\"}"
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DECLINE_COOLDOWN_ACTIVE"));
    }

    @Test
    void cancelAllowsImmediateResendAndPreservesProtectiveEligibility()
            throws Exception {
        UUID senderId = createUser(true, true, "Sender", "can_sender");
        UUID recipientId = createUser(
                true,
                true,
                "Recipient",
                "can_recipient"
        );
        UUID requestId = sendAndReturnId(senderId, recipientId);

        deleteProfile(senderId);

        deleteAs(BASE_URL + "/" + requestId, senderId)
                .andExpect(status().isNoContent())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(content().string(""));

        assertThat(requestStatus(requestId)).isEqualTo("CANCELLED");
        getAs(BASE_URL + "/incoming", recipientId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        restoreProfile(senderId, "can_sender");

        UUID resentId = sendAndReturnId(senderId, recipientId);
        assertThat(resentId).isNotEqualTo(requestId);
        assertThat(requestStatus(resentId)).isEqualTo("PENDING");
    }

    @Test
    void authorizationEligibilityAndDeletedActorEnforceApprovedContracts()
            throws Exception {
        UUID senderId = createUser(true, true, "Sender", "auth_sender");
        UUID recipientId = createUser(
                true,
                true,
                "Recipient",
                "auth_recipient"
        );
        UUID unrelatedId = createUser(
                true,
                true,
                "Unrelated",
                "auth_unrelated"
        );
        UUID nonOnboardedId = createUser(true, false, "NoProfile", null);
        UUID requestId = sendAndReturnId(senderId, recipientId);

        postEmptyAs(BASE_URL + "/" + requestId + "/accept", senderId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
        postEmptyAs(BASE_URL + "/" + requestId + "/decline", senderId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
        deleteAs(BASE_URL + "/" + requestId, recipientId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
        postEmptyAs(BASE_URL + "/" + requestId + "/accept", unrelatedId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
        postEmptyAs(BASE_URL + "/" + UUID.randomUUID() + "/accept", recipientId)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
        assertThat(requestStatus(requestId)).isEqualTo("PENDING");

        postJsonAs(
                BASE_URL,
                nonOnboardedId,
                "{\"recipientId\":\"" + recipientId + "\"}"
        )
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        getAs(BASE_URL + "/incoming", nonOnboardedId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        getAs(BASE_URL + "/outgoing", nonOnboardedId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        UUID tempId = createUser(true, true, "Temp", "temp_req");
        UUID tempRequestId = sendAndReturnId(tempId, recipientId);
        deleteProfile(recipientId);
        postEmptyAs(BASE_URL + "/" + tempRequestId + "/accept", recipientId)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        String deletedToken = token(unrelatedId);
        deleteUser(unrelatedId);
        mockMvc.perform(get(BASE_URL + "/incoming")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + deletedToken))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
                        startsWith("Bearer")))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void bilateralBlocksAndIneligibleCounterpartsFilterBeforePagination()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "page_actor");
        UUID firstVisible = createUser(true, true, "First", "vis_one");
        UUID secondVisible = createUser(true, true, "Second", "vis_two");
        UUID blockedByActor = createUser(true, true, "Blk1", "blk_one");
        UUID blockedActor = createUser(true, true, "Blk2", "blk_two");
        UUID unverified = createUser(false, true, "Unver", "unver_cp");
        UUID profileless = createUser(true, false, "NoProf", null);

        UUID r1 = insertPendingRequest(
                firstVisible,
                actorId,
                FIXTURE_TIME
        );
        UUID r2 = insertPendingRequest(
                secondVisible,
                actorId,
                FIXTURE_TIME.plusSeconds(10)
        );
        insertPendingRequest(
                blockedByActor,
                actorId,
                FIXTURE_TIME.plusSeconds(20)
        );
        insertPendingRequest(
                blockedActor,
                actorId,
                FIXTURE_TIME.plusSeconds(21)
        );
        insertPendingRequest(
                unverified,
                actorId,
                FIXTURE_TIME.plusSeconds(22)
        );
        insertPendingRequest(
                profileless,
                actorId,
                FIXTURE_TIME.plusSeconds(23)
        );
        insertBlock(actorId, blockedByActor);
        insertBlock(blockedActor, actorId);

        mockMvc.perform(get(BASE_URL + "/incoming")
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].requestId")
                        .value(r2.toString()))
                .andExpect(jsonPath("$.items[1].requestId")
                        .value(r1.toString()));

        UUID outTarget = createUser(true, true, "Out", "out_blk");
        UUID outId = sendAndReturnId(actorId, outTarget);
        insertBlock(outTarget, actorId);
        getAs(BASE_URL + "/outgoing", actorId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        assertThat(requestStatus(outId)).isEqualTo("PENDING");
    }

    @Test
    void conflictsAndUnavailableTargetsReturnExpectedCodesWithoutExtraRows()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "conf_actor");
        UUID pendingTarget = createUser(true, true, "Pending", "conf_pend");
        UUID friendTarget = createUser(true, true, "Friend", "conf_friend");
        UUID blockedTarget = createUser(true, true, "Blocked", "conf_blk");

        sendAndReturnId(actorId, pendingTarget);
        long pendingRowsBefore = requestCountForPair(actorId, pendingTarget);
        postJsonAs(
                BASE_URL,
                actorId,
                "{\"recipientId\":\"" + pendingTarget + "\"}"
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PENDING_REQUEST_EXISTS"));
        assertThat(requestCountForPair(actorId, pendingTarget))
                .isEqualTo(pendingRowsBefore);

        UUID friendReqId = sendAndReturnId(actorId, friendTarget);
        postEmptyAs(BASE_URL + "/" + friendReqId + "/accept", friendTarget)
                .andExpect(status().isNoContent());
        long friendRowsBefore = requestCountForPair(actorId, friendTarget);
        postJsonAs(
                BASE_URL,
                actorId,
                "{\"recipientId\":\"" + friendTarget + "\"}"
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_FRIENDS"));
        assertThat(requestCountForPair(actorId, friendTarget))
                .isEqualTo(friendRowsBefore);

        insertBlock(blockedTarget, actorId);
        postJsonAs(
                BASE_URL,
                actorId,
                "{\"recipientId\":\"" + blockedTarget + "\"}"
        )
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TARGET_UNAVAILABLE"));
        assertThat(requestCountForPair(actorId, blockedTarget)).isZero();
    }

    private UUID sendAndReturnId(UUID actorId, UUID recipientId)
            throws Exception {
        MvcResult result = postJsonAs(
                BASE_URL,
                actorId,
                "{\"recipientId\":\"" + recipientId + "\"}"
        )
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(
                objectMapper.readTree(
                        result.getResponse().getContentAsString()
                ).get("requestId").asString()
        );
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
            restoreProfile(userId, username);
        }
        createdUsers.add(userId);
        return userId;
    }

    private void restoreProfile(UUID userId, String username) {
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

    private void clearEmailVerification(UUID userId) {
        jdbcClient.sql(
                "UPDATE users SET email_verified_at = NULL WHERE id = :userId"
        ).param("userId", userId).update();
    }

    private void restoreEmailVerification(UUID userId) {
        jdbcClient.sql("""
                UPDATE users
                SET email_verified_at = :verifiedAt
                WHERE id = :userId
                """)
                .param("verifiedAt", FIXTURE_TIME)
                .param("userId", userId)
                .update();
    }

    private void deleteProfile(UUID userId) {
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :userId")
                .param("userId", userId)
                .update();
    }

    private void deleteUser(UUID userId) {
        jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                .param("userId", userId)
                .update();
        createdUsers.remove(userId);
    }

    private UUID insertPendingRequest(
            UUID requesterId,
            UUID recipientId,
            OffsetDateTime createdAt
    ) {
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
                .param("createdAt", createdAt)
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

    private String requestStatus(UUID requestId) {
        return jdbcClient.sql(
                "SELECT status FROM friend_requests WHERE id = :requestId"
        ).param("requestId", requestId).query(String.class).single();
    }

    private long activeFriendshipCount(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                  AND ended_at IS NULL
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private long requestCountForPair(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM friend_requests
                WHERE LEAST(requester_id, recipient_id) = :lowId
                  AND GREATEST(requester_id, recipient_id) = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private ResultActions getAs(String url, UUID actorId) throws Exception {
        return mockMvc.perform(get(url).header(
                HttpHeaders.AUTHORIZATION,
                "Bearer " + token(actorId)
        ));
    }

    private ResultActions postJsonAs(String url, UUID actorId, String body)
            throws Exception {
        return mockMvc.perform(post(url)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(actorId))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions postEmptyAs(String url, UUID actorId)
            throws Exception {
        return mockMvc.perform(post(url).header(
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

    private String token(UUID userId) {
        return jwtTokenService.generateAccessToken(userId).token();
    }
}
