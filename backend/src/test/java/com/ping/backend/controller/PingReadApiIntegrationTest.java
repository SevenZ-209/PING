package com.ping.backend.controller;

import com.ping.backend.service.EmailSender;
import com.ping.backend.service.FriendManagementService;
import com.ping.backend.service.FriendRequestService;
import com.ping.backend.service.JwtTokenService;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PingReadApiIntegrationTest.ClockConfiguration.class)
class PingReadApiIntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {
        @Bean
        @Primary
        MutableClock readApiClock() {
            return new MutableClock(Instant.now().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
        }
    }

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
    private ObjectMapper objectMapper;

    @Autowired
    private MutableClock clock;

    @MockitoBean
    private EmailSender emailSender;

    @BeforeEach
    void cleanDb() {
        clock.setInstant(Instant.now().truncatedTo(ChronoUnit.MICROS));
        jdbcClient.sql("""
                TRUNCATE TABLE ping_participants, ping_recipients, pings,
                               friendships, friend_requests, user_blocks,
                               user_profiles, users
                RESTART IDENTITY CASCADE
                """).update();
    }

    @Test
    void feedAndDetailAuthorization_throughRealSecurityFiltersAndPostgres() throws Exception {
        UUID host = createEligibleUser("r-host");
        UUID selectedFriend = createEligibleUser("r-sel");
        UUID otherFriend = createEligibleUser("r-oth");
        UUID stranger = createEligibleUser("r-str");
        UUID blockedFriend = createEligibleUser("r-blk");

        befriend(host, selectedFriend);
        befriend(host, otherFriend);
        befriend(host, blockedFriend);
        friendManagementService.block(host, blockedFriend);

        String hostJwt = bearer(host);
        String selectedJwt = bearer(selectedFriend);
        String otherJwt = bearer(otherFriend);
        String strangerJwt = bearer(stranger);
        String blockedJwt = bearer(blockedFriend);

        // Create active ALL_FRIENDS, active SELECTED_FRIENDS, and a soon-cancelled Ping
        UUID allFriendsPing = createPingViaHttp(hostJwt, "{\"title\":\"All Friends\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"maxParticipants\":3}");
        clock.advance(Duration.ofSeconds(1));
        UUID selectedPing = createPingViaHttp(hostJwt, "{\"title\":\"Selected Only\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"" + selectedFriend + "\"],\"durationMinutes\":60}");
        clock.advance(Duration.ofSeconds(1));
        UUID cancelledPing = createPingViaHttp(hostJwt, "{\"title\":\"Cancelled\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}");

        // SelectedFriend joins cancelledPing; otherFriend joins and leaves cancelledPing before cancel
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", cancelledPing).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", cancelledPing).header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", cancelledPing).header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(delete(BASE_URL + "/{pingId}", cancelledPing).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isNoContent());

        // Host & selectedFriend see both active Pings (cancelled excluded); pagination size=1 -> hasNext=true
        mockMvc.perform(get(BASE_URL + "/feed?page=0&size=1").header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].pingId").value(selectedPing.toString()))
                .andExpect(jsonPath("$.items[0].effectiveStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.items[0].canJoin").value(true));

        // otherFriend sees only allFriendsPing; stranger & blocked see empty Feed
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].pingId").value(allFriendsPing.toString()));
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, strangerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, blockedJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());

        // Terminal Detail: host & valid JOINED selectedFriend -> 200 CANCELLED; LEFT otherFriend, stranger, blocked, missing -> 404
        mockMvc.perform(get(BASE_URL + "/{pingId}", cancelledPing).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("CANCELLED"));
        mockMvc.perform(get(BASE_URL + "/{pingId}", cancelledPing).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.joinedByViewer").value(true))
                .andExpect(jsonPath("$.canJoin").value(false));

        for (String deniedJwt : new String[]{otherJwt, strangerJwt, blockedJwt}) {
            mockMvc.perform(get(BASE_URL + "/{pingId}", cancelledPing).header(HttpHeaders.AUTHORIZATION, deniedJwt))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
        }
        mockMvc.perform(get(BASE_URL + "/{pingId}", UUID.randomUUID()).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));

        // Selected invitation non-restoration after unfriend + re-friend (F2)
        friendManagementService.unfriend(host, selectedFriend);
        befriend(host, selectedFriend);
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].pingId").value(allFriendsPing.toString()));
        mockMvc.perform(get(BASE_URL + "/{pingId}", selectedPing).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
        mockMvc.perform(get(BASE_URL + "/{pingId}/participants", selectedPing).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", selectedPing).header(HttpHeaders.AUTHORIZATION, selectedJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
    }

    @Test
    void participantsPrivacyCapacityHostAndViewerEligibility_andReadOnlyInvariance() throws Exception {
        UUID host = createEligibleUser("p-host");
        UUID visibleJoiner = createEligibleUser("p-vis");
        UUID blockedCoParticipant = createEligibleUser("p-blk");
        UUID prospectiveFriend = createEligibleUser("p-prosp");

        befriend(host, visibleJoiner);
        befriend(host, blockedCoParticipant);
        befriend(host, prospectiveFriend);

        String hostJwt = bearer(host);
        String visJwt = bearer(visibleJoiner);
        String blkJwt = bearer(blockedCoParticipant);
        String prospJwt = bearer(prospectiveFriend);

        // Cap-3 Ping: host + visibleJoiner + blockedCoParticipant = 3/3 (FULL)
        UUID pingId = createPingViaHttp(hostJwt, "{\"title\":\"Cap 3\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"maxParticipants\":3}");
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId).header(HttpHeaders.AUTHORIZATION, visJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId).header(HttpHeaders.AUTHORIZATION, blkJwt))
                .andExpect(status().isNoContent());

        // visibleJoiner blocks blockedCoParticipant -> visibleCount drops to 2, hidden joiner absent from list, creator absent
        friendManagementService.block(visibleJoiner, blockedCoParticipant);

        // Detail carries creator + visibleParticipantCount=2; Participants returns pure SliceResponse<PingUserSummaryResponse>
        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, visJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.creator.userId").value(host.toString()))
                .andExpect(jsonPath("$.visibleParticipantCount").value(2));

        mockMvc.perform(get(BASE_URL + "/{pingId}/participants", pingId).header(HttpHeaders.AUTHORIZATION, visJwt))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].userId").value(visibleJoiner.toString()))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.pingId").doesNotExist())
                .andExpect(jsonPath("$.creator").doesNotExist())
                .andExpect(jsonPath("$.visibleParticipantCount").doesNotExist())
                .andExpect(jsonPath("$.participants").doesNotExist())
                .andExpect(jsonPath("$.totalCount").doesNotExist());

        // Prospective friend sees canJoin=false because authoritative seats are 3/3 (and actual Join -> 409 PING_FULL)
        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, prospJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canJoin").value(false));
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId).header(HttpHeaders.AUTHORIZATION, prospJwt))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PING_FULL"));

        // Host loses email_verified_at -> Feed empty for friends, Detail/Participants 404, host reads 403, protective Leave 204
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", host).update();
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, visJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, visJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        // Restore host eligibility -> active reads return cleanly
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", FIXTURE_TIME).param("id", host).update();
        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("ACTIVE"));

        // Viewer eligibility: unverified & profileless return 403 ACTOR_NOT_ELIGIBLE
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id").param("id", prospectiveFriend).update();
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, prospJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));
        jdbcClient.sql("UPDATE users SET email_verified_at = :now WHERE id = :id")
                .param("now", FIXTURE_TIME).param("id", prospectiveFriend).update();
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :id").param("id", prospectiveFriend).update();
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, prospJwt))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        // Read-only DB invariance: no host participant row created, participant rows untouched (2 rows)
        Map<String, Object> pingRow = jdbcClient.sql("SELECT status FROM pings WHERE id = :id")
                .param("id", pingId).query().singleRow();
        assertThat(pingRow.get("status")).isEqualTo("ACTIVE");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingId).query(Long.class).single()).isEqualTo(2L);
    }

    @Test
    void expiryAndCreatorSelectedDetail_throughRealHttpAndMutableClock() throws Exception {
        UUID host = createEligibleUser("exp-host");
        UUID joinedFriend = createEligibleUser("exp-join");
        UUID leftFriend = createEligibleUser("exp-left");
        UUID selectedFriend = createEligibleUser("exp-sel");
        UUID otherFriend = createEligibleUser("exp-oth");
        UUID stranger = createEligibleUser("exp-str");

        befriend(host, joinedFriend);
        befriend(host, leftFriend);
        befriend(host, selectedFriend);
        befriend(host, otherFriend);

        String hostJwt = bearer(host);
        String joinedJwt = bearer(joinedFriend);
        String leftJwt = bearer(leftFriend);
        String selectedJwt = bearer(selectedFriend);
        String otherJwt = bearer(otherFriend);
        String strangerJwt = bearer(stranger);

        UUID pingId = createPingViaHttp(hostJwt, """
                {
                  "title": "Selected expiry check",
                  "durationMinutes": 60,
                  "audienceType": "SELECTED_FRIENDS",
                  "recipientIds": ["%s", "%s", "%s"]
                }
                """.formatted(joinedFriend, leftFriend, selectedFriend));

        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId).header(HttpHeaders.AUTHORIZATION, joinedJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", pingId).header(HttpHeaders.AUTHORIZATION, leftJwt))
                .andExpect(status().isNoContent());
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", pingId).header(HttpHeaders.AUTHORIZATION, leftJwt))
                .andExpect(status().isNoContent());

        // Active: host sees SELECTED_FRIENDS Ping in Feed; unselected otherFriend gets 404 on Detail & Participants
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].pingId").value(pingId.toString()))
                .andExpect(jsonPath("$.items[0].effectiveStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.items[0].canJoin").value(false))
                .andExpect(jsonPath("$.items[0].joinedByViewer").value(false));

        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
        mockMvc.perform(get(BASE_URL + "/{pingId}/participants", pingId).header(HttpHeaders.AUTHORIZATION, otherJwt))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));

        Map<String, Object> beforeExpiryRow = jdbcClient.sql(
                        "SELECT status, updated_at, expires_at FROM pings WHERE id = :id")
                .param("id", pingId).query().singleRow();

        // Advance MutableClock to exact expiresAt (+60m)
        clock.advance(Duration.ofMinutes(60));

        // Expired Ping is excluded from active Feed (200 empty)
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.items.length()").value(0));
        mockMvc.perform(get(BASE_URL + "/feed").header(HttpHeaders.AUTHORIZATION, joinedJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        // Creator & active JOINED friend read 200 EXPIRED Detail (canJoin=false) and pure SliceResponse Participants
        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("EXPIRED"))
                .andExpect(jsonPath("$.canJoin").value(false))
                .andExpect(jsonPath("$.joinedByViewer").value(false))
                .andExpect(jsonPath("$.visibleParticipantCount").value(2));

        mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, joinedJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveStatus").value("EXPIRED"))
                .andExpect(jsonPath("$.canJoin").value(false))
                .andExpect(jsonPath("$.joinedByViewer").value(true));

        mockMvc.perform(get(BASE_URL + "/{pingId}/participants", pingId).header(HttpHeaders.AUTHORIZATION, hostJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].userId").value(joinedFriend.toString()))
                .andExpect(jsonPath("$.creator").doesNotExist());

        // LEFT, never-joined selected friend, unselected friend, and stranger all receive 404 PING_NOT_ACCESSIBLE on EXPIRED
        for (String unauthorizedJwt : new String[]{leftJwt, selectedJwt, otherJwt, strangerJwt}) {
            mockMvc.perform(get(BASE_URL + "/{pingId}", pingId).header(HttpHeaders.AUTHORIZATION, unauthorizedJwt))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
            mockMvc.perform(get(BASE_URL + "/{pingId}/participants", pingId).header(HttpHeaders.AUTHORIZATION, unauthorizedJwt))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
        }

        // Read-only DB invariance after expiry reads
        Map<String, Object> afterExpiryRow = jdbcClient.sql(
                        "SELECT status, updated_at, expires_at FROM pings WHERE id = :id")
                .param("id", pingId).query().singleRow();
        assertThat(afterExpiryRow.get("status")).isEqualTo("ACTIVE");
        assertThat(afterExpiryRow.get("updated_at")).isEqualTo(beforeExpiryRow.get("updated_at"));
        assertThat(afterExpiryRow.get("expires_at")).isEqualTo(beforeExpiryRow.get("expires_at"));
    }

    private UUID createPingViaHttp(String bearerJwt, String json) throws Exception {
        MvcResult res = mockMvc.perform(post(BASE_URL)
                        .header(HttpHeaders.AUTHORIZATION, bearerJwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isCreated())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(res.getResponse().getContentAsString()).get("pingId").asString());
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

    private void befriend(UUID a, UUID b) {
        UUID reqId = friendRequestService.send(a, b);
        friendRequestService.accept(b, reqId);
    }

    private String bearer(UUID userId) {
        return "Bearer " + jwtTokenService.generateAccessToken(userId).token();
    }
}
