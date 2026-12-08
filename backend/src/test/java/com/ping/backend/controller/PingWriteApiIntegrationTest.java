package com.ping.backend.controller;

import com.ping.backend.service.EmailSender;
import com.ping.backend.service.FriendManagementService;
import com.ping.backend.service.FriendRequestService;
import com.ping.backend.service.JwtTokenService;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class PingWriteApiIntegrationTest {

    private static final String BASE_URL = "/api/v1/pings";
    private static final OffsetDateTime FIXTURE_TIME = OffsetDateTime.of(2026, 12, 7, 5, 0, 0, 0, ZoneOffset.UTC);

    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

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
    private FriendRequestService friendRequestService;

    @Autowired
    private FriendManagementService friendManagementService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private EmailSender emailSender;

    @BeforeEach
    void cleanDb() {
        jdbcClient.sql("""
                TRUNCATE TABLE ping_participants, ping_recipients, pings,
                               friendships, friend_requests, user_blocks,
                               user_profiles, users
                RESTART IDENTITY CASCADE
                """).update();
    }

    @Test
    void createEditJoinLeaveAndCancel_endToEndHttpAndPostgreSqlContracts() throws Exception {
        UUID host = createEligibleUser("api-host");
        UUID selectedFriend = createEligibleUser("api-sel");
        UUID otherFriend = createEligibleUser("api-oth");
        UUID unverifiedFriend = createEligibleUser("api-unv");

        UUID hostSelFriendship = befriend(host, selectedFriend);
        befriend(host, otherFriend);
        befriend(host, unverifiedFriend);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", unverifiedFriend).update();

        String hostJwt = bearer(host);
        String selectedJwt = bearer(selectedFriend);
        String otherJwt = bearer(otherFriend);

        // 1. ALL_FRIENDS Create (defaults category -> OTHER, no recipients, no host participant)
        MvcResult createAll = mockMvc.perform(post(BASE_URL)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Coffee Hangout\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"maxParticipants\":2}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(1)))
                .andReturn();
        UUID pingAllId = UUID.fromString(objectMapper.readTree(createAll.getResponse().getContentAsString()).get("pingId").asString());

        Map<String, Object> pingAllRow = jdbcClient.sql("SELECT category, status FROM pings WHERE id = :id")
                .param("id", pingAllId).query().singleRow();
        assertThat(pingAllRow.get("category")).isEqualTo("OTHER");
        assertThat(pingAllRow.get("status")).isEqualTo("ACTIVE");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_recipients WHERE ping_id = :id")
                .param("id", pingAllId).query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id AND user_id = :u")
                .param("id", pingAllId).param("u", host).query(Long.class).single()).isZero();

        // 2. SELECTED_FRIENDS Create w/ exact pinned generation + uniform PD-10 404 failure
        mockMvc.perform(post(BASE_URL)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Bad Sel\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"" + unverifiedFriend + "\"],\"durationMinutes\":60}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_RECIPIENTS_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("One or more selected recipients are unavailable."));

        MvcResult createSel = mockMvc.perform(post(BASE_URL)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Selected Dinner\",\"category\":\"FOOD\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"" + selectedFriend + "\"],\"durationMinutes\":60}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID pingSelId = UUID.fromString(objectMapper.readTree(createSel.getResponse().getContentAsString()).get("pingId").asString());
        assertThat(jdbcClient.sql("SELECT friendship_id FROM ping_recipients WHERE ping_id = :p AND recipient_id = :r")
                .param("p", pingSelId).param("r", selectedFriend).query(UUID.class).single())
                .isEqualTo(hostSelFriendship);

        // 3. Edit presence semantics: update both -> omit location, blank note -> no-op preserves updated_at -> non-creator 404
        mockMvc.perform(patch(BASE_URL + "/{pingId}", pingAllId)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"locationText\":\"Cafe One\",\"note\":\"Table 4\"}"))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        mockMvc.perform(patch(BASE_URL + "/{pingId}", pingAllId)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"   \"}"))
                .andExpect(status().isNoContent());

        Map<String, Object> editedRow = jdbcClient.sql("SELECT location_text, note, updated_at FROM pings WHERE id = :id")
                .param("id", pingAllId).query().singleRow();
        assertThat(editedRow.get("location_text")).isEqualTo("Cafe One");
        assertThat(editedRow.get("note")).isNull();

        OffsetDateTime updatedAtBeforeNoOp = jdbcClient.sql("SELECT updated_at FROM pings WHERE id = :id")
                .param("id", pingAllId).query(OffsetDateTime.class).single();

        mockMvc.perform(patch(BASE_URL + "/{pingId}", pingAllId)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"locationText\":\"Cafe One\"}"))
                .andExpect(status().isNoContent());
        assertThat(jdbcClient.sql("SELECT updated_at FROM pings WHERE id = :id")
                .param("id", pingAllId).query(OffsetDateTime.class).single())
                .isEqualTo(updatedAtBeforeNoOp);

        mockMvc.perform(patch(BASE_URL + "/{pingId}", pingAllId)
                        .header(HttpHeaders.AUTHORIZATION, selectedJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"Nope\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));

        // 4. Join, idempotent retry, PING_FULL 409, Leave, LEFT retry, and terminal outcomes
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingAllId).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingAllId).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingAllId).header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PING_FULL"));

        // Unverified participant can still execute protective Leave!
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", selectedFriend).update();
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", pingAllId).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", pingAllId).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNoContent());

        // Restore selectedFriend, let otherFriend join & host unverified protective Cancel -> terminal Leave returns 409 for JOINED, 404 for LEFT
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", FIXTURE_TIME).param("id", selectedFriend).update();
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingAllId).header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isNoContent());

        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", host).update();
        mockMvc.perform(delete(BASE_URL + "/{pingId}", pingAllId).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isNoContent());

        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", pingAllId).header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACTIVE"));
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", pingAllId).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));

        // Selected invitation non-restoration after unfriend + re-friend
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", FIXTURE_TIME).param("id", host).update();
        friendManagementService.unfriend(host, selectedFriend);
        befriend(host, selectedFriend);
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingSelId).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
    }

    @Test
    void scopedPostgreSqlLockContentionThroughHttp_maps55P03To409PingBusy() throws Exception {
        UUID host = createEligibleUser("busy-host");
        UUID friend = createEligibleUser("busy-friend");
        befriend(host, friend);

        MvcResult created = mockMvc.perform(post(BASE_URL)
                        .header(HttpHeaders.AUTHORIZATION, bearer(host))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Busy Ping\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID pingId = UUID.fromString(objectMapper.readTree(created.getResponse().getContentAsString()).get("pingId").asString());

        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<Void> holder = executor.submit(() -> {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            template.setReadOnly(false);
            template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            template.executeWithoutResult(status -> {
                jdbcClient.sql("SELECT id FROM pings WHERE id = :id FOR UPDATE")
                        .param("id", pingId)
                        .query(UUID.class)
                        .single();
                lockHeld.countDown();
                try {
                    if (!releaseLock.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting for lock release");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while holding lock", ex);
                }
            });
            return null;
        });

        try {
            assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue();
            mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId)
                            .header(HttpHeaders.AUTHORIZATION, bearer(friend)))
                    .andExpect(status().isConflict())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(jsonPath("$.code").value("PING_BUSY"));
        } finally {
            releaseLock.countDown();
            holder.get(10, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
    }

    @Test
    void structuralRecipientValidationAndUniformPd10_throughRealHttpAndPostgres() throws Exception {
        UUID host = createEligibleUser("pd10-host");
        UUID missingRecipient = UUID.randomUUID();
        UUID unverifiedFriend = createEligibleUser("pd10-unv");
        UUID profilelessFriend = createEligibleUser("pd10-noprof");
        UUID nonFriend = createEligibleUser("pd10-nonf");
        UUID blockedFriend = createEligibleUser("pd10-blk");

        befriend(host, unverifiedFriend);
        befriend(host, profilelessFriend);
        befriend(host, blockedFriend);
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", unverifiedFriend).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", profilelessFriend).update();
        friendManagementService.block(host, blockedFriend);

        String hostJwt = bearer(host);

        // 1. Structural recipient errors: ALL_FRIENDS non-null -> INVALID_REQUEST; SELECTED_FRIENDS structural -> INVALID_PING_RECIPIENTS (never PD-10 404)
        for (String allFriendsBad : List.of(
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"recipientIds\":[],\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"recipientIds\":[\"" + nonFriend + "\"],\"durationMinutes\":60}"
        )) {
            mockMvc.perform(post(BASE_URL)
                            .header(HttpHeaders.AUTHORIZATION, hostJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(allFriendsBad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }

        List<UUID> fiftyOne = new ArrayList<>(51);
        for (int i = 0; i < 51; i++) {
            fiftyOne.add(UUID.randomUUID());
        }
        String fiftyOneJson = objectMapper.writeValueAsString(fiftyOne);
        for (String badBody : List.of(
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":null,\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[],\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"" + nonFriend + "\",\"" + nonFriend + "\"],\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[null],\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"" + host + "\"],\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":" + fiftyOneJson + ",\"durationMinutes\":60}"
        )) {
            mockMvc.perform(post(BASE_URL)
                            .header(HttpHeaders.AUTHORIZATION, hostJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PING_RECIPIENTS"));
        }

        // 2. Uniform PD-10 404 PING_RECIPIENTS_UNAVAILABLE across all 5 unavailability reasons
        for (UUID badRecipient : List.of(missingRecipient, unverifiedFriend, profilelessFriend, nonFriend, blockedFriend)) {
            mockMvc.perform(post(BASE_URL)
                            .header(HttpHeaders.AUTHORIZATION, hostJwt)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"Sel\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"" + badRecipient + "\"],\"durationMinutes\":60}"))
                    .andExpect(status().isNotFound())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(jsonPath("$.code").value("PING_RECIPIENTS_UNAVAILABLE"))
                    .andExpect(jsonPath("$.message").value("One or more selected recipients are unavailable."));
        }
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM pings").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_recipients").query(Long.class).single()).isZero();
    }

    @Test
    void protectiveProfilelessCreatorAndParticipant_canCancelAndLeaveWhileNormalWritesFail403() throws Exception {
        UUID host = createEligibleUser("np-host");
        UUID participant = createEligibleUser("np-part");
        UUID friendshipId = befriend(host, participant);

        String hostJwt = bearer(host);
        String partJwt = bearer(participant);

        MvcResult created = mockMvc.perform(post(BASE_URL)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Profileless Test\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}"))
                .andExpect(status().isCreated())
                .andReturn();
        UUID pingId = UUID.fromString(objectMapper.readTree(created.getResponse().getContentAsString()).get("pingId").asString());
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId).header(HttpHeaders.AUTHORIZATION, partJwt))
                .andExpect(status().isNoContent());

        // Remove participant's profile -> normal Join fails 403, protective Leave succeeds 204
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", participant).update();
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId).header(HttpHeaders.AUTHORIZATION, partJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", pingId).header(HttpHeaders.AUTHORIZATION, partJwt))
                .andExpect(status().isNoContent());

        Map<String, Object> leftRow = jdbcClient.sql(
                "SELECT status, friendship_id FROM ping_participants WHERE ping_id = :p AND user_id = :u"
        ).param("p", pingId).param("u", participant).query().singleRow();
        assertThat(leftRow.get("status")).isEqualTo("LEFT");
        assertThat(leftRow.get("friendship_id")).isEqualTo(friendshipId);

        // Remove host's profile -> Create & Edit fail 403, protective Cancel succeeds 204
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", host).update();
        mockMvc.perform(post(BASE_URL)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Blocked\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        mockMvc.perform(patch(BASE_URL + "/{pingId}", pingId)
                        .header(HttpHeaders.AUTHORIZATION, hostJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"Blocked\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        mockMvc.perform(delete(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isNoContent());
        assertThat(jdbcClient.sql("SELECT status FROM pings WHERE id = :id").param("id", pingId).query(String.class).single())
                .isEqualTo("CANCELLED");
    }

    private UUID createEligibleUser(String prefix) {
        UUID userId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, display_name, email_verified_at, created_at, updated_at)
                VALUES (:id, :email, 'hash', :displayName, :now, :now, :now)
                """)
                .param("id", userId)
                .param("email", prefix + "-" + userId + "@ping.test")
                .param("displayName", "Display " + prefix)
                .param("now", FIXTURE_TIME)
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username, friend_list_visibility, created_at, updated_at)
                VALUES (:id, :username, 'FRIENDS_ONLY', :now, :now)
                """)
                .param("id", userId)
                .param("username", ("u_" + prefix.replace('-', '_') + "_" + userId.toString().substring(0, 6)).toLowerCase())
                .param("now", FIXTURE_TIME)
                .update();
        return userId;
    }

    private UUID befriend(UUID a, UUID b) {
        UUID reqId = friendRequestService.send(a, b);
        return friendRequestService.accept(b, reqId);
    }

    private String bearer(UUID userId) {
        return "Bearer " + jwtTokenService.generateAccessToken(userId).token();
    }
}
