package com.ping.backend.controller;

import com.ping.backend.entity.FriendRequestStatus;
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

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class UserDiscoveryApiIntegrationTest {

    private static final String SEARCH_URL = "/api/v1/users/search";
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
    void verifiedOnboardedActorSearchesAndExcludesSelfWithAllowlistAndHeaders()
            throws Exception {
        UUID actorId = createUser(
                true,
                true,
                "Minh Self",
                "minh_self",
                "avatars/self"
        );
        UUID exactUserId = createUser(
                true,
                true,
                "Other Person",
                "minhanh",
                "avatars/exact"
        );
        UUID partialDisplayId = createUser(
                true,
                true,
                "Minh Tuan",
                "tuan_user",
                "avatars/partial"
        );

        searchAs(actorId, "minhanh")
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                        "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(4)))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(exactUserId.toString()))
                .andExpect(jsonPath("$.items[0].username").value("minhanh"))
                .andExpect(jsonPath("$.items[0].displayName")
                        .value("Other Person"))
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("NONE"))
                .andExpect(jsonPath("$.items[0].avatarObjectKey")
                        .doesNotExist())
                .andExpect(jsonPath("$.items[0].email").doesNotExist())
                .andExpect(jsonPath("$.items[0].requestId").doesNotExist());

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("q", "Minh")
                        .param("actorId", exactUserId.toString())
                        .param("viewerId", exactUserId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(partialDisplayId.toString()));

        searchAs(actorId, "@minhanh")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(exactUserId.toString()));

        searchAs(actorId, "minh_self")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void searchSupportsCaseAndVietnameseAccentInsensitiveMatching()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "vn_actor", null);
        UUID targetId = createUser(
                true,
                true,
                "Nguyễn Đỗ Minh Anh",
                "viet_target",
                null
        );

        searchAs(actorId, "nguyen do minh")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(targetId.toString()));

        searchAs(actorId, "NGUYỄN ĐỖ")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(targetId.toString()));

        searchAs(actorId, "@VIET_TARGET")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(targetId.toString()));

        searchAs(actorId, "example.com")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void searchExcludesUnverifiedProfilelessAndBothBlockDirectionsBeforePagination()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "filter_actor", null);
        UUID firstVisibleId = createUser(
                true,
                true,
                "Filter Match One",
                "aaa_visible",
                null
        );
        UUID secondVisibleId = createUser(
                true,
                true,
                "Filter Match Two",
                "bbb_visible",
                null
        );
        UUID actorBlockedId = createUser(
                true,
                true,
                "Filter Match Blocked By Actor",
                "ccc_blocked",
                null
        );
        UUID targetBlockedId = createUser(
                true,
                true,
                "Filter Match Blocked Actor",
                "ddd_blocked",
                null
        );
        UUID thirdPartyId = createUser(
                true,
                true,
                "Unrelated User",
                "third_party",
                null
        );
        createUser(
                false,
                true,
                "Filter Match Unverified",
                "eee_unverified",
                null
        );
        createUser(
                true,
                false,
                "Filter Match Profileless",
                null,
                null
        );

        insertBlock(actorId, actorBlockedId);
        insertBlock(targetBlockedId, actorId);
        insertBlock(thirdPartyId, secondVisibleId);

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("q", "Filter Match")
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(firstVisibleId.toString()))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(secondVisibleId.toString()));
    }

    @Test
    void searchMapsAllRelationshipContextsAndIgnoresTerminalHistory()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "rel_actor", null);
        UUID strangerId = createUser(
                true,
                true,
                "Context Match Stranger",
                "aaa_stranger",
                null
        );
        UUID friendId = createUser(
                true,
                true,
                "Context Match Friend",
                "bbb_friend",
                null
        );
        UUID outgoingId = createUser(
                true,
                true,
                "Context Match Outgoing",
                "ccc_outgoing",
                null
        );
        UUID incomingId = createUser(
                true,
                true,
                "Context Match Incoming",
                "ddd_incoming",
                null
        );
        UUID declinedId = createUser(
                true,
                true,
                "Context Match Declined",
                "eee_declined",
                null
        );

        insertFriendship(actorId, friendId);
        insertFriendRequest(actorId, outgoingId, FriendRequestStatus.PENDING);
        insertFriendRequest(incomingId, actorId, FriendRequestStatus.PENDING);
        insertFriendRequest(actorId, declinedId, FriendRequestStatus.DECLINED);

        searchAs(actorId, "Context Match")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(5))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(strangerId.toString()))
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("NONE"))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(friendId.toString()))
                .andExpect(jsonPath("$.items[1].relationshipContext")
                        .value("FRIEND"))
                .andExpect(jsonPath("$.items[2].userId")
                        .value(outgoingId.toString()))
                .andExpect(jsonPath("$.items[2].relationshipContext")
                        .value("OUTGOING_PENDING"))
                .andExpect(jsonPath("$.items[3].userId")
                        .value(incomingId.toString()))
                .andExpect(jsonPath("$.items[3].relationshipContext")
                        .value("INCOMING_PENDING"))
                .andExpect(jsonPath("$.items[4].userId")
                        .value(declinedId.toString()))
                .andExpect(jsonPath("$.items[4].relationshipContext")
                        .value("NONE"))
                .andExpect(jsonPath("$.items[2].requestId").doesNotExist())
                .andExpect(jsonPath("$.items[3].requestId").doesNotExist());
    }

    @Test
    void searchPaginationPreservesOrderingHasNextAndValidation()
            throws Exception {
        UUID actorId = createUser(true, true, "Actor", "page_actor", null);
        UUID exactId = createUser(
                true,
                true,
                "Unrelated Display",
                "minh",
                null
        );
        UUID firstPartialId = createUser(
                true,
                true,
                "Minh First",
                "aaa_minh",
                null
        );
        UUID secondPartialId = createUser(
                true,
                true,
                "Minh Second",
                "bbb_minh",
                null
        );

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("q", "minh")
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(exactId.toString()))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(firstPartialId.toString()));

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("q", "minh")
                        .param("page", "1")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(secondPartialId.toString()));

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("q", "minh")
                        .param("size", "51"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("q", "minh")
                        .param("sort", "username,asc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId))
                        .param("q", "minh")
                        .param("page", "201")
                        .param("size", "50"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
    }

    @Test
    void emptyAndShortQueriesReturnEmptyForEligibleAnd403ForIneligibleActor()
            throws Exception {
        UUID eligibleId = createUser(
                true,
                true,
                "Eligible",
                "empty_eligible",
                null
        );
        UUID unverifiedId = createUser(
                false,
                true,
                "Unverified",
                "empty_unverified",
                null
        );
        UUID nonOnboardedId = createUser(
                true,
                false,
                "NonOnboarded",
                null,
                null
        );

        for (String query : List.of("", "   ", "a", "@a")) {
            searchAs(eligibleId, query)
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL,
                            "no-store"))
                    .andExpect(jsonPath("$.items").isArray())
                    .andExpect(jsonPath("$.items").isEmpty())
                    .andExpect(jsonPath("$.page").value(0))
                    .andExpect(jsonPath("$.size").value(20))
                    .andExpect(jsonPath("$.hasNext").value(false));
        }

        searchAs(unverifiedId, "minh")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        searchAs(nonOnboardedId, "minh")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        searchAs(nonOnboardedId, "")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
    }

    @Test
    void unauthenticatedAndDeletedAccountReturn401() throws Exception {
        mockMvc.perform(get(SEARCH_URL).param("q", "minh"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
                        startsWith("Bearer")))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        UUID deletedId = createUser(
                true,
                true,
                "Deleted",
                "deleted_actor",
                null
        );
        String deletedToken = token(deletedId);
        deleteUser(deletedId);

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + deletedToken)
                        .param("q", "minh"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE,
                        "Bearer"))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void invalidSearchInputsUseApprovedErrorMappings() throws Exception {
        UUID actorId = createUser(true, true, "Actor", "error_actor", null);

        searchAs(actorId, "@ab")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_USERNAME_SEARCH"));

        searchAs(actorId, "@minh anh")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_USERNAME_SEARCH"));

        searchAs(actorId, "😀".repeat(101))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("QUERY_TOO_LONG"));

        mockMvc.perform(get(SEARCH_URL)
                        .header(HttpHeaders.AUTHORIZATION,
                                "Bearer " + token(actorId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username,
            String avatarObjectKey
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
                        user_id, username, avatar_object_key,
                        created_at, updated_at
                    ) VALUES (
                        :userId, :username, :avatarObjectKey,
                        :createdAt, :updatedAt
                    )
                    """)
                    .param("userId", userId)
                    .param("username", username)
                    .param("avatarObjectKey", avatarObjectKey)
                    .param("createdAt", FIXTURE_TIME)
                    .param("updatedAt", FIXTURE_TIME)
                    .update();
        }
        createdUsers.add(userId);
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
                .param("createdAt", FIXTURE_TIME)
                .update();
    }

    private void insertFriendRequest(
            UUID requesterId,
            UUID recipientId,
            FriendRequestStatus status
    ) {
        OffsetDateTime resolvedAt = status == FriendRequestStatus.PENDING
                ? null
                : FIXTURE_TIME;
        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id, status,
                    created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId, :status,
                    :createdAt, :resolvedAt
                )
                """)
                .param("id", UUID.randomUUID())
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("status", status.name())
                .param("createdAt", FIXTURE_TIME)
                .param(
                        "resolvedAt",
                        resolvedAt,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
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

    private void deleteUser(UUID userId) {
        jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                .param("userId", userId)
                .update();
        createdUsers.remove(userId);
    }

    private ResultActions searchAs(UUID actorId, String query)
            throws Exception {
        return mockMvc.perform(get(SEARCH_URL)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(actorId))
                .param("q", query));
    }

    private String token(UUID userId) {
        return jwtTokenService.generateAccessToken(userId).token();
    }
}
