package com.ping.backend.controller;

import com.ping.backend.config.properties.JwtProperties;
import com.ping.backend.entity.UserPair;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.service.EmailSender;
import com.ping.backend.service.JwtTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class FriendSystemCrossEndpointIntegrationTest {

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

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private JwtProperties jwtProperties;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RelationshipAdvisoryLock relationshipAdvisoryLock;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private EmailSender emailSender;

    private final List<UUID> createdUsers = new ArrayList<>();
    private final List<CountDownLatch> heldLockLatches = new ArrayList<>();
    private ExecutorService lockExecutor;

    @AfterEach
    void cleanup() throws InterruptedException {
        for (CountDownLatch latch : heldLockLatches) {
            latch.countDown();
        }
        heldLockLatches.clear();

        if (lockExecutor != null) {
            lockExecutor.shutdownNow();
            assertThat(lockExecutor.awaitTermination(10, TimeUnit.SECONDS))
                    .isTrue();
            lockExecutor = null;
        }

        for (UUID userId : createdUsers) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUsers.clear();
    }

    @Test
    void all20SocialRoutes_enforceAuthenticationNoSessionAndPreserveAuthContract()
            throws Exception {
        UUID sampleTargetId = UUID.randomUUID();
        UUID sampleRequestId = UUID.randomUUID();
        List<RouteSpec> socialRoutes = all20SocialRoutes(
                sampleTargetId,
                sampleRequestId
        );
        assertThat(socialRoutes).hasSize(20);

        UUID deletedUserId = createUser(
                true,
                true,
                "Deleted User",
                "deleted_cross_user"
        );
        String deletedUserToken = token(deletedUserId);
        String expiredToken = expiredToken(deletedUserId);
        deleteUser(deletedUserId);

        for (RouteSpec route : socialRoutes) {
            assertUnauthorized(mockMvc.perform(route.buildRequest(null)));
            assertUnauthorized(
                    mockMvc.perform(route.buildRequest("not-a-jwt"))
            );
            assertUnauthorized(
                    mockMvc.perform(route.buildRequest(expiredToken))
            );
            assertUnauthorized(
                    mockMvc.perform(route.buildRequest(deletedUserToken))
            );
        }

        UUID actorId = createUser(
                true,
                true,
                "Auth Actor",
                "auth_actor_cross"
        );
        UUID otherId = createUser(
                true,
                true,
                "Other Target",
                "other_target_cross"
        );
        String actorToken = token(actorId);

        MvcResult meResult = mockMvc.perform(
                        request(HttpMethod.GET, "/api/v1/users/me")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + actorToken
                                )
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.id").value(actorId.toString()))
                .andExpect(jsonPath("$.email").value(actorId + "@example.com"))
                .andExpect(jsonPath("$.displayName").value("Auth Actor"))
                .andExpect(jsonPath("$.emailVerified").value(true))
                .andReturn();
        assertThat(meResult.getRequest().getSession(false)).isNull();
        assertUnauthorized(
                mockMvc.perform(request(HttpMethod.GET, "/api/v1/users/me"))
        );

        MvcResult spoofedRead = mockMvc.perform(
                        request(HttpMethod.GET, "/api/v1/users/me/profile")
                                .param("actorId", otherId.toString())
                                .param("viewerId", otherId.toString())
                                .param("requesterId", otherId.toString())
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + actorToken
                                )
                )
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.userId").value(actorId.toString()))
                .andReturn();
        assertThat(spoofedRead.getRequest().getSession(false)).isNull();

        mockMvc.perform(
                        request(HttpMethod.POST, "/api/v1/friend-requests")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + actorToken
                                )
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"recipientId":"%s","actorId":"%s"}
                                        """.formatted(otherId, otherId))
                )
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void completeCrossEndpointLifecycle_staysConsistentAcrossAllSocialSurfaces()
            throws Exception {
        UUID aliceId = createUser(true, false, "Alice Cross", null);
        UUID bobId = createUser(true, false, "Bob Cross", null);
        UUID carolId = createUser(true, true, "Carol Observer", "carol_obs");

        perform(HttpMethod.GET, "/api/v1/users/me/onboarding", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(1)))
                .andExpect(jsonPath("$.completed").value(false));

        perform(
                HttpMethod.POST,
                "/api/v1/users/me/onboarding",
                aliceId,
                "{\"username\":\"alice_cross\"}"
        ).andExpect(status().isNoContent());

        perform(
                HttpMethod.POST,
                "/api/v1/users/me/onboarding",
                bobId,
                "{\"username\":\"bob_cross\"}"
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/me/onboarding", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completed").value(true));

        perform(
                HttpMethod.POST,
                "/api/v1/users/me/onboarding",
                aliceId,
                "{\"username\":\"alice_retry\"}"
        )
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_ONBOARDED"));

        perform(
                HttpMethod.PATCH,
                "/api/v1/users/me/profile/display-name",
                aliceId,
                "{\"displayName\":\"Alice Updated\"}"
        ).andExpect(status().isNoContent());

        perform(
                HttpMethod.PATCH,
                "/api/v1/users/me/profile/bio",
                aliceId,
                "{\"bio\":\"Spontaneous coffee walks\"}"
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/me/profile", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(6)))
                .andExpect(jsonPath("$.userId").value(aliceId.toString()))
                .andExpect(jsonPath("$.username").value("alice_cross"))
                .andExpect(jsonPath("$.displayName").value("Alice Updated"))
                .andExpect(jsonPath("$.bio").value("Spontaneous coffee walks"))
                .andExpect(jsonPath("$.friendListVisibility")
                        .value("PRIVATE"))
                .andExpect(jsonPath("$.friendCount").value(0));

        perform(HttpMethod.GET, "/api/v1/users/" + aliceId + "/profile", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.friendCount").value(nullValue()));

        perform(
                HttpMethod.GET,
                "/api/v1/users/search?q=bob_cross",
                aliceId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(4)))
                .andExpect(jsonPath("$.items[0].userId").value(bobId.toString()))
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("NONE"));

        MvcResult sendResult = perform(
                HttpMethod.POST,
                "/api/v1/friend-requests",
                aliceId,
                "{\"recipientId\":\"%s\"}".formatted(bobId)
        )
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$", aMapWithSize(1)))
                .andReturn();
        String requestId = objectMapper
                .readTree(sendResult.getResponse().getContentAsString())
                .get("requestId")
                .asString();

        perform(HttpMethod.GET, "/api/v1/friend-requests/outgoing", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].requestId").value(requestId))
                .andExpect(jsonPath("$.items[0].userId").value(bobId.toString()))
                .andExpect(jsonPath("$.items[0].username").value("bob_cross"));

        perform(HttpMethod.GET, "/api/v1/friend-requests/incoming", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].requestId").value(requestId))
                .andExpect(jsonPath("$.items[0].userId").value(aliceId.toString()))
                .andExpect(jsonPath("$.items[0].username").value("alice_cross"));

        perform(
                HttpMethod.GET,
                "/api/v1/users/search?q=bob_cross",
                aliceId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("OUTGOING_PENDING"));
        perform(
                HttpMethod.GET,
                "/api/v1/users/search?q=alice_cross",
                bobId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("INCOMING_PENDING"));

        perform(
                HttpMethod.POST,
                "/api/v1/friend-requests/" + requestId + "/accept",
                bobId,
                null
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/friend-requests/incoming", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
        perform(HttpMethod.GET, "/api/v1/friend-requests/outgoing", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));

        perform(HttpMethod.GET, "/api/v1/users/me/friends", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].userId").value(bobId.toString()));
        perform(HttpMethod.GET, "/api/v1/users/me/friends", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].userId").value(aliceId.toString()));

        perform(
                HttpMethod.GET,
                "/api/v1/users/search?q=bob_cross",
                aliceId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("FRIEND"));

        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/profile", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(1));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/friends", aliceId, null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("FRIEND_LIST_NOT_ACCESSIBLE"));

        perform(
                HttpMethod.PATCH,
                "/api/v1/users/me/friend-list-visibility",
                bobId,
                "{\"visibility\":\"FRIENDS_ONLY\"}"
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/profile", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(1));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/friends", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].userId").value(aliceId.toString()));

        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/profile", carolId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(nullValue()));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/friends", carolId, null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("FRIEND_LIST_NOT_ACCESSIBLE"));

        perform(
                HttpMethod.PATCH,
                "/api/v1/users/me/friend-list-visibility",
                bobId,
                "{\"visibility\":\"PRIVATE\"}"
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/profile", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(1));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/friends", aliceId, null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("FRIEND_LIST_NOT_ACCESSIBLE"));
        perform(HttpMethod.GET, "/api/v1/users/me/profile", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(1));

        perform(
                HttpMethod.PATCH,
                "/api/v1/users/me/friend-list-visibility",
                bobId,
                "{\"visibility\":\"PUBLIC\"}"
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/profile", carolId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(nullValue()));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/friends", carolId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)));

        perform(
                HttpMethod.DELETE,
                "/api/v1/users/me/friends/" + bobId,
                aliceId,
                null
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/me/profile", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(0));
        perform(HttpMethod.GET, "/api/v1/users/me/profile", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(0));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/profile", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(nullValue()));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/friends", carolId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
        perform(
                HttpMethod.GET,
                "/api/v1/users/search?q=bob_cross",
                aliceId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("NONE"));

        perform(
                HttpMethod.POST,
                "/api/v1/friend-requests",
                bobId,
                "{\"recipientId\":\"%s\"}".formatted(aliceId)
        ).andExpect(status().isCreated());

        perform(
                HttpMethod.PUT,
                "/api/v1/users/me/blocked-users/" + bobId,
                aliceId,
                null
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/search?q=bob_cross", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
        perform(HttpMethod.GET, "/api/v1/users/search?q=alice_cross", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/profile", aliceId, null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROFILE_NOT_ACCESSIBLE"));
        perform(HttpMethod.GET, "/api/v1/users/" + aliceId + "/profile", bobId, null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROFILE_NOT_ACCESSIBLE"));
        perform(HttpMethod.GET, "/api/v1/users/" + bobId + "/friends", aliceId, null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("FRIEND_LIST_NOT_ACCESSIBLE"));
        perform(
                HttpMethod.POST,
                "/api/v1/friend-requests",
                aliceId,
                "{\"recipientId\":\"%s\"}".formatted(bobId)
        )
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TARGET_UNAVAILABLE"));
        perform(HttpMethod.GET, "/api/v1/users/me/blocked-users", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].userId").value(bobId.toString()));
        perform(HttpMethod.GET, "/api/v1/users/me/blocked-users", bobId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));

        perform(
                HttpMethod.DELETE,
                "/api/v1/users/me/blocked-users/" + bobId,
                aliceId,
                null
        ).andExpect(status().isNoContent());

        perform(HttpMethod.GET, "/api/v1/users/me/blocked-users", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
        perform(HttpMethod.GET, "/api/v1/friend-requests/incoming", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
        perform(HttpMethod.GET, "/api/v1/users/me/friends", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
        perform(HttpMethod.GET, "/api/v1/users/search?q=bob_cross", aliceId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("NONE"));
    }

    @Test
    void crossEndpointPrivacy_filtersBlockedMembersPrePaginationAndHandlesProfilelessBlocked()
            throws Exception {
        UUID viewerId = createUser(true, true, "Viewer User", "viewer_priv");
        UUID ownerId = createUser(true, true, "Public Owner", "owner_priv");
        UUID visibleFriendId = createUser(
                true,
                true,
                "Visible Friend",
                "visible_priv"
        );
        UUID blockedFriendId = createUser(
                true,
                true,
                "Blocked Friend",
                "blocked_priv"
        );
        UUID profilelessId = createUser(
                false,
                false,
                "Profileless Blocked",
                null
        );
        UUID outsiderId = createUser(true, true, "Outsider", "outsider_priv");

        perform(
                HttpMethod.PATCH,
                "/api/v1/users/me/friend-list-visibility",
                ownerId,
                "{\"visibility\":\"PUBLIC\"}"
        ).andExpect(status().isNoContent());

        insertFriendship(ownerId, visibleFriendId, FIXTURE_TIME.minusMinutes(10));
        insertFriendship(ownerId, blockedFriendId, FIXTURE_TIME.minusMinutes(5));
        perform(
                HttpMethod.PUT,
                "/api/v1/users/me/blocked-users/" + blockedFriendId,
                viewerId,
                null
        ).andExpect(status().isNoContent());
        perform(
                HttpMethod.PUT,
                "/api/v1/users/me/blocked-users/" + profilelessId,
                viewerId,
                null
        ).andExpect(status().isNoContent());

        perform(
                HttpMethod.GET,
                "/api/v1/users/" + ownerId + "/friends?size=1",
                viewerId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(visibleFriendId.toString()))
                .andExpect(jsonPath("$.hasNext").value(false));

        String blockedJson = perform(
                HttpMethod.GET,
                "/api/v1/users/me/blocked-users",
                viewerId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(2)))
                .andReturn()
                .getResponse()
                .getContentAsString();
        JsonNode blockedItems = objectMapper.readTree(blockedJson).get("items");
        JsonNode profilelessEntry = null;
        for (JsonNode item : blockedItems) {
            if (profilelessId.toString().equals(item.get("userId").asString())) {
                profilelessEntry = item;
            }
        }
        assertThat(profilelessEntry).isNotNull();
        assertThat(profilelessEntry.has("username")).isTrue();
        assertThat(profilelessEntry.get("username").isNull()).isTrue();
        assertThat(profilelessEntry.get("displayName").asString())
                .isEqualTo("Profileless Blocked");

        String requestBody = mockMvc.perform(
                        request(HttpMethod.POST, "/api/v1/friend-requests")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + token(viewerId)
                                )
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"recipientId\":\"%s\"}"
                                        .formatted(outsiderId))
                )
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        String requestId = objectMapper
                .readTree(requestBody)
                .get("requestId")
                .asString();

        for (String path : List.of(
                "/api/v1/friend-requests/" + requestId + "/accept",
                "/api/v1/friend-requests/" + requestId + "/decline"
        )) {
            perform(HttpMethod.POST, path, ownerId, null)
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
        }
        perform(
                HttpMethod.DELETE,
                "/api/v1/friend-requests/" + requestId,
                ownerId,
                null
        )
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));

        perform(
                HttpMethod.DELETE,
                "/api/v1/friend-requests/" + requestId,
                viewerId,
                null
        ).andExpect(status().isNoContent());

        perform(
                HttpMethod.POST,
                "/api/v1/friend-requests/" + requestId + "/accept",
                ownerId,
                null
        )
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
    }

    @Test
    void eligibilityMatrixAcrossAll20Endpoints_separatesOnboardingSocialAndProtectiveRules()
            throws Exception {
        UUID unverifiedId = createUser(
                false,
                false,
                "Unverified Actor",
                null
        );
        UUID unonboardedId = createUser(
                true,
                false,
                "Verified Unonboarded",
                null
        );
        UUID eligiblePeerId = createUser(
                true,
                true,
                "Eligible Peer",
                "elig_peer"
        );
        UUID secondEligiblePeerId = createUser(
                true,
                true,
                "Second Eligible Peer",
                "elig_peer_2"
        );
        UUID unverifiedRequestId = insertPendingRequest(
                eligiblePeerId,
                unverifiedId,
                FIXTURE_TIME.minusMinutes(2)
        );
        UUID unonboardedRequestId = insertPendingRequest(
                eligiblePeerId,
                unonboardedId,
                FIXTURE_TIME.minusSeconds(30)
        );
        UUID outgoingToCancelId = insertPendingRequest(
                unonboardedId,
                secondEligiblePeerId,
                FIXTURE_TIME.minusMinutes(1)
        );

        perform(
                HttpMethod.GET,
                "/api/v1/users/me/onboarding",
                unverifiedId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.completed").value(false));
        assertActorNotEligible(
                HttpMethod.POST,
                "/api/v1/users/me/onboarding",
                unverifiedId,
                "{\"username\":\"unverif_try\"}"
        );

        List<RouteSpec> socialOnlyRoutes = List.of(
                new RouteSpec(HttpMethod.GET, "/api/v1/users/me/profile", null),
                new RouteSpec(
                        HttpMethod.GET,
                        "/api/v1/users/" + eligiblePeerId + "/profile",
                        null
                ),
                new RouteSpec(
                        HttpMethod.PATCH,
                        "/api/v1/users/me/profile/display-name",
                        "{\"displayName\":\"Changed\"}"
                ),
                new RouteSpec(
                        HttpMethod.PATCH,
                        "/api/v1/users/me/profile/bio",
                        "{\"bio\":\"Hello\"}"
                ),
                new RouteSpec(
                        HttpMethod.GET,
                        "/api/v1/users/search?q=elig",
                        null
                ),
                new RouteSpec(
                        HttpMethod.POST,
                        "/api/v1/friend-requests",
                        "{\"recipientId\":\"%s\"}".formatted(eligiblePeerId)
                ),
                new RouteSpec(
                        HttpMethod.GET,
                        "/api/v1/friend-requests/incoming",
                        null
                ),
                new RouteSpec(
                        HttpMethod.GET,
                        "/api/v1/friend-requests/outgoing",
                        null
                ),
                new RouteSpec(HttpMethod.GET, "/api/v1/users/me/friends", null),
                new RouteSpec(
                        HttpMethod.GET,
                        "/api/v1/users/" + eligiblePeerId + "/friends",
                        null
                ),
                new RouteSpec(
                        HttpMethod.PATCH,
                        "/api/v1/users/me/friend-list-visibility",
                        "{\"visibility\":\"PUBLIC\"}"
                )
        );

        for (RouteSpec route : socialOnlyRoutes) {
            assertActorNotEligible(
                    route.method(),
                    route.path(),
                    unverifiedId,
                    route.jsonBody()
            );
            assertActorNotEligible(
                    route.method(),
                    route.path(),
                    unonboardedId,
                    route.jsonBody()
            );
        }

        assertActorNotEligible(
                HttpMethod.POST,
                "/api/v1/friend-requests/" + unverifiedRequestId + "/accept",
                unverifiedId,
                null
        );
        assertActorNotEligible(
                HttpMethod.POST,
                "/api/v1/friend-requests/" + unonboardedRequestId + "/accept",
                unonboardedId,
                null
        );
        perform(
                HttpMethod.POST,
                "/api/v1/friend-requests/" + unverifiedRequestId + "/accept",
                unonboardedId,
                null
        )
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));

        perform(
                HttpMethod.POST,
                "/api/v1/friend-requests/" + unverifiedRequestId + "/decline",
                unverifiedId,
                null
        ).andExpect(status().isNoContent());
        perform(
                HttpMethod.DELETE,
                "/api/v1/friend-requests/" + outgoingToCancelId,
                unonboardedId,
                null
        ).andExpect(status().isNoContent());
        perform(
                HttpMethod.PUT,
                "/api/v1/users/me/blocked-users/" + eligiblePeerId,
                unverifiedId,
                null
        ).andExpect(status().isNoContent());
        perform(HttpMethod.GET, "/api/v1/users/me/blocked-users", unverifiedId, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)));
        perform(
                HttpMethod.DELETE,
                "/api/v1/users/me/blocked-users/" + eligiblePeerId,
                unverifiedId,
                null
        ).andExpect(status().isNoContent());
        perform(
                HttpMethod.DELETE,
                "/api/v1/users/me/friends/" + eligiblePeerId,
                unverifiedId,
                null
        ).andExpect(status().isNoContent());
    }

    @Test
    void httpContracts415ObservationAndAdvisoryLockContention_preserveBoundaries()
            throws Exception {
        UUID aliceId = createUser(true, true, "Lock Alice", "lock_alice");
        UUID bobId = createUser(true, true, "Lock Bob", "lock_bob");
        UUID carolId = createUser(true, true, "Lock Carol", "lock_carol");

        mockMvc.perform(
                        request(HttpMethod.PATCH, "/api/v1/users/me/profile/bio")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + token(aliceId)
                                )
                                .contentType(MediaType.TEXT_PLAIN)
                                .content("bio")
                )
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"))
                .andExpect(content().string(""));

        mockMvc.perform(
                        request(HttpMethod.PATCH, "/api/v1/users/me/profile/bio")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + token(aliceId)
                                )
                                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                                .content("{\"bio\":\"bio\"}")
                )
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"))
                .andExpect(content().string(""));

        mockMvc.perform(
                        request(HttpMethod.PATCH, "/api/v1/users/me/profile/bio")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + token(aliceId)
                                )
                                .content("{\"bio\":\"bio\"}")
                )
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"))
                .andExpect(content().string(""));

        perform(
                HttpMethod.GET,
                "/api/v1/users/search?q=lock_bob&q=lock_carol",
                aliceId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));

        perform(
                HttpMethod.GET,
                "/api/v1/users/search?q=lock_bob&page=0&page=1",
                aliceId,
                null
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0));

        perform(
                HttpMethod.POST,
                "/api/v1/friend-requests",
                aliceId,
                "{\"recipientId\":\"%s\",\"recipientId\":\"%s\"}"
                        .formatted(bobId, carolId)
        ).andExpect(status().isCreated());
        assertThat(requestCountForPair(aliceId, bobId)).isEqualTo(0);
        assertThat(requestCountForPair(aliceId, carolId)).isEqualTo(1);

        UUID pendingAliceToBob = insertPendingRequest(
                aliceId,
                bobId,
                FIXTURE_TIME
        );

        HeldLock heldLock = acquireAndHoldLock(UserPair.of(aliceId, bobId));
        try {
            long startNanos = System.nanoTime();
            perform(
                    HttpMethod.POST,
                    "/api/v1/friend-requests/" + pendingAliceToBob + "/accept",
                    carolId,
                    null
            )
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
            perform(
                    HttpMethod.POST,
                    "/api/v1/friend-requests/" + pendingAliceToBob + "/decline",
                    carolId,
                    null
            )
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
            perform(
                    HttpMethod.DELETE,
                    "/api/v1/friend-requests/" + pendingAliceToBob,
                    carolId,
                    null
            )
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
            perform(
                    HttpMethod.POST,
                    "/api/v1/friend-requests/" + pendingAliceToBob + "/accept",
                    aliceId,
                    null
            )
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));
            perform(
                    HttpMethod.DELETE,
                    "/api/v1/friend-requests/" + pendingAliceToBob,
                    bobId,
                    null
            )
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));

            long unauthorizedElapsedMs = Duration.ofNanos(
                    System.nanoTime() - startNanos
            ).toMillis();
            assertThat(unauthorizedElapsedMs).isLessThan(1500);
            assertThat(heldLock.holderFuture().isDone()).isFalse();

            perform(
                    HttpMethod.POST,
                    "/api/v1/friend-requests",
                    aliceId,
                    "{\"recipientId\":\"%s\"}".formatted(bobId)
            )
                    .andExpect(status().isConflict())
                    .andExpect(header().string(
                            HttpHeaders.CACHE_CONTROL,
                            "no-cache, no-store, max-age=0, must-revalidate"
                    ))
                    .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                    .andExpect(jsonPath("$.code").value("RELATIONSHIP_BUSY"))
                    .andExpect(jsonPath("$.message").value(
                            "The relationship is temporarily busy. Please try again."
                    ));
            assertThat(requestCountForPair(aliceId, bobId)).isEqualTo(1);
        } finally {
            heldLock.releaseLatch().countDown();
            heldLock.holderFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private HeldLock acquireAndHoldLock(UserPair pair) throws Exception {
        if (lockExecutor == null) {
            lockExecutor = Executors.newSingleThreadExecutor();
        }
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        heldLockLatches.add(release);

        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        Future<Void> future = lockExecutor.submit(() -> {
            template.executeWithoutResult(status -> {
                relationshipAdvisoryLock.acquire(pair);
                acquired.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Timed out waiting to release advisory lock"
                        );
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(
                            "Interrupted while holding advisory lock",
                            exception
                    );
                }
            });
            return null;
        });

        assertThat(acquired.await(10, TimeUnit.SECONDS)).isTrue();
        return new HeldLock(release, future);
    }

    private List<RouteSpec> all20SocialRoutes(UUID userId, UUID requestId) {
        return List.of(
                new RouteSpec(HttpMethod.GET, "/api/v1/users/me/onboarding", null),
                new RouteSpec(
                        HttpMethod.POST,
                        "/api/v1/users/me/onboarding",
                        "{\"username\":\"sample_name\"}"
                ),
                new RouteSpec(HttpMethod.GET, "/api/v1/users/me/profile", null),
                new RouteSpec(
                        HttpMethod.GET,
                        "/api/v1/users/" + userId + "/profile",
                        null
                ),
                new RouteSpec(
                        HttpMethod.PATCH,
                        "/api/v1/users/me/profile/display-name",
                        "{\"displayName\":\"Sample Name\"}"
                ),
                new RouteSpec(
                        HttpMethod.PATCH,
                        "/api/v1/users/me/profile/bio",
                        "{\"bio\":\"Sample Bio\"}"
                ),
                new RouteSpec(HttpMethod.GET, "/api/v1/users/search?q=sample", null),
                new RouteSpec(
                        HttpMethod.POST,
                        "/api/v1/friend-requests",
                        "{\"recipientId\":\"%s\"}".formatted(userId)
                ),
                new RouteSpec(HttpMethod.GET, "/api/v1/friend-requests/incoming", null),
                new RouteSpec(HttpMethod.GET, "/api/v1/friend-requests/outgoing", null),
                new RouteSpec(
                        HttpMethod.POST,
                        "/api/v1/friend-requests/" + requestId + "/accept",
                        null
                ),
                new RouteSpec(
                        HttpMethod.POST,
                        "/api/v1/friend-requests/" + requestId + "/decline",
                        null
                ),
                new RouteSpec(
                        HttpMethod.DELETE,
                        "/api/v1/friend-requests/" + requestId,
                        null
                ),
                new RouteSpec(HttpMethod.GET, "/api/v1/users/me/friends", null),
                new RouteSpec(
                        HttpMethod.GET,
                        "/api/v1/users/" + userId + "/friends",
                        null
                ),
                new RouteSpec(
                        HttpMethod.DELETE,
                        "/api/v1/users/me/friends/" + userId,
                        null
                ),
                new RouteSpec(HttpMethod.GET, "/api/v1/users/me/blocked-users", null),
                new RouteSpec(
                        HttpMethod.PUT,
                        "/api/v1/users/me/blocked-users/" + userId,
                        null
                ),
                new RouteSpec(
                        HttpMethod.DELETE,
                        "/api/v1/users/me/blocked-users/" + userId,
                        null
                ),
                new RouteSpec(
                        HttpMethod.PATCH,
                        "/api/v1/users/me/friend-list-visibility",
                        "{\"visibility\":\"PUBLIC\"}"
                )
        );
    }

    private ResultActions perform(
            HttpMethod method,
            String url,
            UUID actorId,
            String jsonBody
    ) throws Exception {
        return mockMvc.perform(
                new RouteSpec(method, url, jsonBody).buildRequest(token(actorId))
        );
    }

    private void assertActorNotEligible(
            HttpMethod method,
            String url,
            UUID actorId,
            String jsonBody
    ) throws Exception {
        perform(method, url, actorId, jsonBody)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
    }

    private void assertUnauthorized(ResultActions resultActions)
            throws Exception {
        MvcResult result = resultActions
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(
                        HttpHeaders.WWW_AUTHENTICATE,
                        startsWith("Bearer")
                ))
                .andExpect(content()
                        .contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message")
                        .value("Authentication is required"))
                .andReturn();
        assertThat(result.getRequest().getSession(false)).isNull();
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

    private void insertFriendship(
            UUID firstId,
            UUID secondId,
            OffsetDateTime createdAt
    ) {
        UserPair pair = UserPair.of(firstId, secondId);
        jdbcClient.sql("""
                INSERT INTO friendships (
                    id, user_low_id, user_high_id, created_at, ended_at
                ) VALUES (
                    :id, :lowId, :highId, :createdAt, NULL
                )
                """)
                .param("id", UUID.randomUUID())
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .param("createdAt", createdAt)
                .update();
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

    private String token(UUID userId) {
        return jwtTokenService.generateAccessToken(userId).token();
    }

    private String expiredToken(UUID userId) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(userId.toString())
                .issuer(jwtProperties.issuer())
                .audience(List.of(jwtProperties.audience()))
                .issuedAt(now.minusSeconds(1200))
                .expiresAt(now.minusSeconds(300))
                .build();
        return jwtEncoder.encode(
                JwtEncoderParameters.from(
                        JwsHeader.with(MacAlgorithm.HS256).build(),
                        claims
                )
        ).getTokenValue();
    }

    private record RouteSpec(
            HttpMethod method,
            String path,
            String jsonBody
    ) {
        MockHttpServletRequestBuilder buildRequest(String bearerToken) {
            MockHttpServletRequestBuilder builder = request(method, path);
            if (bearerToken != null) {
                builder.header(
                        HttpHeaders.AUTHORIZATION,
                        "Bearer " + bearerToken
                );
            }
            if (jsonBody != null) {
                builder.contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody);
            }
            return builder;
        }
    }

    private record HeldLock(
            CountDownLatch releaseLatch,
            Future<Void> holderFuture
    ) {
    }
}
