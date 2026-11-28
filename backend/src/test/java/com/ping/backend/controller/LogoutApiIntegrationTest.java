package com.ping.backend.controller;

import com.ping.backend.dto.auth.LogoutRequest;
import com.ping.backend.config.properties.JwtProperties;
import com.ping.backend.security.RefreshTokenGenerator;
import com.ping.backend.service.EmailSender;
import com.ping.backend.service.JwtTokenService;
import com.ping.backend.service.RefreshTokenIssuanceService;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import com.ping.backend.dto.auth.RefreshRequest;
import com.ping.backend.dto.auth.RefreshTokenIssuanceResult;
import org.junit.jupiter.api.AfterEach;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.OffsetDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import jakarta.servlet.ServletException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "jwt.issuer=ping-backend",
        "jwt.audience=ping-api",
        "jwt.access-token-ttl=15m",
        "auth.refresh-token-ttl=30d",
        "auth.session-ttl=90d"
})
@AutoConfigureMockMvc
@Import({
        LogoutApiIntegrationTest.ClockConfiguration.class,
        LogoutApiIntegrationTest.TestController.class
})
class LogoutApiIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    @RestController
    static class TestController {

        @GetMapping("/api/v1/test/logout-principal")
        public Map<String, String> principal(
                @AuthenticationPrincipal Jwt jwt
        ) {
            return Map.of("userId", jwt.getSubject());
        }
    }

    private static final String REFRESH_URL =
            "/api/v1/auth/refresh";

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-01-01T00:00:00Z");

    private static final String LOGOUT_URL = "/api/v1/auth/logout";

    private final List<UUID> createdUserIds =
            new ArrayList<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock mutableTestClock() {
            return new MutableClock(
                    INITIAL_TIME,
                    ZoneOffset.UTC
            );
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock mutableClock;

    @Autowired
    private JwtProperties jwtProperties;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private RefreshTokenIssuanceService issuanceService;

    @Autowired
    private RefreshTokenGenerator refreshTokenGenerator;

    @MockitoBean
    private EmailSender emailSender;

    @Autowired
    private JwtTokenService jwtTokenService;

    @BeforeEach
    void resetClock() {
        mutableClock.setInstant(INITIAL_TIME);
    }


    private UUID createUser() {
        UUID userId = UUID.randomUUID();

        jdbcClient.sql("""
            INSERT INTO users
                (id, email, password_hash, display_name)
            VALUES
                (:id, :email, :passwordHash, :displayName)
            """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", "Test User")
                .update();

        createdUserIds.add(userId);

        return userId;
    }


    private RefreshTokenIssuanceResult issueRefreshToken(UUID userId) {
        return issuanceService.issue(userId);
    }


    private Map<String, Object> findSession(UUID sessionId) {
        return jdbcClient.sql("""
            SELECT id, user_id, created_at,
                   expires_at, revoked_at
            FROM auth_sessions
            WHERE id = :sessionId
            """)
                .param("sessionId", sessionId)
                .query()
                .singleRow();
    }


    private Map<String, Object> findTokenByHash(String tokenHash) {
        return jdbcClient.sql("""
            SELECT id, session_id, token_hash,
                   created_at, expires_at, consumed_at
            FROM auth_refresh_tokens
            WHERE token_hash = :tokenHash
            """)
                .param("tokenHash", tokenHash)
                .query()
                .singleRow();
    }


    private long countSessions(UUID userId) {
        return jdbcClient.sql("""
            SELECT COUNT(*)
            FROM auth_sessions
            WHERE user_id = :userId
            """)
                .param("userId", userId)
                .query(Long.class)
                .single();
    }

    private long countTokens(UUID sessionId) {
        return jdbcClient.sql("""
            SELECT COUNT(*)
            FROM auth_refresh_tokens
            WHERE session_id = :sessionId
            """)
                .param("sessionId", sessionId)
                .query(Long.class)
                .single();
    }

    private long countUnconsumedTokens(UUID sessionId) {
        return jdbcClient.sql("""
            SELECT COUNT(*)
            FROM auth_refresh_tokens
            WHERE session_id = :sessionId
              AND consumed_at IS NULL
            """)
                .param("sessionId", sessionId)
                .query(Long.class)
                .single();
    }


    private Instant readTimestamp(
            Map<String, Object> row,
            String column
    ) {
        if (!row.containsKey(column)) {
            throw new IllegalArgumentException(
                    "Missing timestamp column: " + column
            );
        }

        Object value = row.get(column);

        if (value == null) {
            return null;
        }

        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant();
        }

        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }

        if (value instanceof Instant instant) {
            return instant;
        }

        throw new IllegalStateException(
                "Unsupported timestamp value: " + column
        );
    }

    private void expectInvalidRefreshToken(ResultActions result)
            throws Exception {

        result.andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ))
                .andExpect(jsonPath("$.code")
                        .value("INVALID_REFRESH_TOKEN"))
                .andExpect(jsonPath("$.message")
                        .value("Invalid or expired refresh token"))
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(jsonPath("$.refreshToken").doesNotExist());
    }


    private String generateExpiredAccessToken(UUID userId) {
        Instant now = Instant.now();

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(userId.toString())
                .issuer(jwtProperties.issuer())
                .audience(List.of(jwtProperties.audience()))
                .issuedAt(now.minus(Duration.ofMinutes(20)))
                .expiresAt(now.minus(Duration.ofMinutes(5)))
                .build();

        JwsHeader header = JwsHeader
                .with(MacAlgorithm.HS256)
                .build();

        return jwtEncoder.encode(
                JwtEncoderParameters.from(header, claims)
        ).getTokenValue();
    }


    private ResultActions performRefreshRequest(String rawToken)
            throws Exception {

        String requestBody = objectMapper.writeValueAsString(
                new RefreshRequest(rawToken)
        );

        return mockMvc.perform(
                post(REFRESH_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody)
        );
    }


    private ResultActions performRawLogoutRequest(String body) throws Exception {
        return mockMvc.perform(post(LOGOUT_URL)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions performLogoutRequest(String rawToken) throws Exception {
        return performRawLogoutRequest(objectMapper.writeValueAsString(
                new LogoutRequest(rawToken)));
    }

    private void expectLogoutSuccess(String rawToken) throws Exception {
        performLogoutRequest(rawToken)
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
    }

    private Map<String, Object> tokenRow(String rawToken) {
        return findTokenByHash(refreshTokenGenerator.hash(rawToken));
    }

    private void assertRevokedAt(UUID sessionId, Instant time) {
        assertThat(readTimestamp(findSession(sessionId), "revoked_at"))
                .isEqualTo(time);
    }

    @AfterEach
    void cleanupTestData() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId).update();
        }
        createdUserIds.clear();
    }

    @Test
    void logout_withValidToken_revokesSessionAndPreservesExistingAccessJwt() throws Exception {
        UUID userId = createUser();
        var issuance = issueRefreshToken(userId);
        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();
        String accessToken = jwtTokenService.generateAccessToken(userId).token();
        var originalToken = tokenRow(rawToken);
        mutableClock.advance(Duration.ofDays(10));
        expectLogoutSuccess(rawToken);
        assertRevokedAt(sessionId, mutableClock.instant());
        expectInvalidRefreshToken(performRefreshRequest(rawToken));
        mockMvc.perform(get("/api/v1/test/logout-principal")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(result -> assertThat(result.getRequest().getSession(false)).isNull());
        assertThat(tokenRow(rawToken)).isEqualTo(originalToken);
        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_whenRepeated_preservesRevocationTimestamp() throws Exception {
        var issuance = issueRefreshToken(createUser());
        String rawToken = issuance.rawRefreshToken();
        mutableClock.advance(Duration.ofDays(5));
        expectLogoutSuccess(rawToken);
        Instant firstTime = mutableClock.instant();
        var session = findSession(issuance.sessionId());
        var token = tokenRow(rawToken);
        mutableClock.advance(Duration.ofDays(1));
        expectLogoutSuccess(rawToken);
        assertRevokedAt(issuance.sessionId(), firstTime);
        assertThat(findSession(issuance.sessionId())).isEqualTo(session);
        assertThat(tokenRow(rawToken)).isEqualTo(token);
    }

    @Test
    void logout_withUnknownToken_returns204WithoutMutation() throws Exception {
        var issuance = issueRefreshToken(createUser());
        var session = findSession(issuance.sessionId());
        var token = tokenRow(issuance.rawRefreshToken());
        String unknown = refreshTokenGenerator.generate();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM auth_refresh_tokens WHERE token_hash = :hash")
                .param("hash", refreshTokenGenerator.hash(unknown)).query(Long.class).single()).isZero();
        expectLogoutSuccess(unknown);
        assertThat(findSession(issuance.sessionId())).isEqualTo(session);
        assertThat(tokenRow(issuance.rawRefreshToken())).isEqualTo(token);
    }

    @Test
    void logout_withExpiredToken_returns204WithoutMutation() throws Exception {
        var issuance = issueRefreshToken(createUser());
        var session = findSession(issuance.sessionId());
        var token = tokenRow(issuance.rawRefreshToken());
        mutableClock.setInstant(issuance.refreshTokenExpiresAt());
        assertThat(issuance.sessionExpiresAt()).isAfter(mutableClock.instant());
        expectLogoutSuccess(issuance.rawRefreshToken());
        assertThat(findSession(issuance.sessionId())).isEqualTo(session);
        assertThat(tokenRow(issuance.rawRefreshToken())).isEqualTo(token);
    }

    @Test
    void logout_withConsumedToken_revokesSessionAndRejectsReplacement() throws Exception {
        var issuance = issueRefreshToken(createUser());
        String rawToken = issuance.rawRefreshToken();
        mutableClock.advance(Duration.ofDays(10));
        String body = performRefreshRequest(rawToken).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String replacement = objectMapper.readTree(body).get("refreshToken").asText();
        var originalRow = tokenRow(rawToken);
        var replacementRow = tokenRow(replacement);
        mutableClock.advance(Duration.ofDays(5));
        expectLogoutSuccess(rawToken);
        assertRevokedAt(issuance.sessionId(), mutableClock.instant());
        expectInvalidRefreshToken(performRefreshRequest(replacement));
        assertThat(tokenRow(rawToken)).isEqualTo(originalRow);
        assertThat(tokenRow(replacement)).isEqualTo(replacementRow);
        assertThat(countTokens(issuance.sessionId())).isEqualTo(2L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"refreshToken\":null}", "{\"refreshToken\":\"\"}",
            "{\"refreshToken\":\"   \"}", "{\"refreshToken\":\"invalid-token\"}"})
    void logout_withInvalidTokenField_returns400(String body) throws Exception {
        performRawLogoutRequest(body).andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid refresh token format"));
    }

    @Test
    void logout_withoutRequestBody_returns400() throws Exception {
        mockMvc.perform(post(LOGOUT_URL).contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    void logout_withMalformedJson_returns400() throws Exception {
        performRawLogoutRequest("{\"refreshToken\":").andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"refreshToken\":1111111111111111111111111111111111111111114}",
            "{\"refreshToken\":true}", "{\"refreshToken\":{}}", "{\"refreshToken\":[]}"})
    void logout_withIncorrectTokenFieldType_returns400(String body) throws Exception {
        performRawLogoutRequest(body).andExpect(status().isBadRequest());
    }

    @Test
    void logout_withUnsupportedContentType_returns415() throws Exception {
        mockMvc.perform(post(LOGOUT_URL).contentType(MediaType.TEXT_PLAIN).content("A".repeat(43)))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void logout_withExpiredBearer_returns401WithoutMutation() throws Exception {
        UUID userId = createUser();
        var issuance = issueRefreshToken(userId);
        var session = findSession(issuance.sessionId());
        var token = tokenRow(issuance.rawRefreshToken());
        mockMvc.perform(post(LOGOUT_URL).contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + generateExpiredAccessToken(userId))
                        .content(objectMapper.writeValueAsString(new LogoutRequest(issuance.rawRefreshToken()))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Authentication is required"));
        assertThat(findSession(issuance.sessionId())).isEqualTo(session);
        assertThat(tokenRow(issuance.rawRefreshToken())).isEqualTo(token);
    }

    @Test
    void logout_whenTransactionFails_propagatesExceptionAndAllowsRecovery() throws Exception {
        var issuance = issueRefreshToken(createUser());
        String rawToken = issuance.rawRefreshToken();
        var session = findSession(issuance.sessionId());
        var token = tokenRow(rawToken);
        String constraint = "test_logout_" + UUID.randomUUID().toString().replace("-", "");
        jdbcClient.sql("ALTER TABLE auth_sessions ADD CONSTRAINT " + constraint
                + " CHECK (id <> '" + issuance.sessionId() + "'::uuid OR revoked_at IS NULL)").update();
        try {
            assertThatThrownBy(() -> performLogoutRequest(rawToken))
                    .isInstanceOf(ServletException.class)
                    .hasRootCauseInstanceOf(java.sql.SQLException.class)
                    .satisfies(exception -> {
                        Throwable root = exception;
                        while (root.getCause() != null && root.getCause() != root) {
                            root = root.getCause();
                        }
                        assertThat(((java.sql.SQLException) root).getSQLState()).isEqualTo("23514");
                        assertThat(root.getMessage()).contains(constraint);
                    });
            assertThat(findSession(issuance.sessionId())).isEqualTo(session);
            assertThat(tokenRow(rawToken)).isEqualTo(token);
        } finally {
            jdbcClient.sql("ALTER TABLE auth_sessions DROP CONSTRAINT IF EXISTS " + constraint).update();
        }
        mutableClock.advance(Duration.ofDays(1));
        expectLogoutSuccess(rawToken);
        assertRevokedAt(issuance.sessionId(), mutableClock.instant());
    }
}
