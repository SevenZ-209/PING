
package com.ping.backend.controller;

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
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doCallRealMethod;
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
        RefreshTokenApiIntegrationTest.ClockConfiguration.class,
        RefreshTokenApiIntegrationTest.TestController.class
})
class RefreshTokenApiIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    @RestController
    static class TestController {

        @GetMapping("/api/v1/test/refresh-principal")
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

    private static final Duration REFRESH_TOKEN_TTL =
            Duration.ofDays(30);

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
    private JwtDecoder jwtDecoder;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private RefreshTokenIssuanceService issuanceService;

    @Autowired
    private RefreshTokenGenerator refreshTokenGenerator;

    @MockitoBean
    private EmailSender emailSender;

    @MockitoSpyBean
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


    private ResultActions performRawRefreshRequest(String requestBody)
            throws Exception {

        return mockMvc.perform(
                post(REFRESH_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody)
        );
    }


    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"refreshToken\":null}",
            "{\"refreshToken\":\"\"}",
            "{\"refreshToken\":\"   \"}",
            "{\"refreshToken\":\"invalid-token\"}"
    })
    void refresh_withInvalidTokenField_returns400(
            String requestBody
    ) throws Exception {

        performRawRefreshRequest(requestBody)
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ))
                .andExpect(jsonPath("$.code")
                        .value("INVALID_REFRESH_REQUEST"))
                .andExpect(jsonPath("$.message")
                        .value("Invalid refresh token format"))
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(jsonPath("$.refreshToken").doesNotExist());
    }

    @AfterEach
    void cleanupTestData() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("""
                            DELETE FROM users
                            WHERE id = :userId
                            """)
                    .param("userId", userId)
                    .update();
        }

        createdUserIds.clear();
    }


    @Test
    void refresh_withValidToken_returns200AndRotatesTokens()
            throws Exception {

        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String originalRawToken = issuance.rawRefreshToken();

        String originalTokenHash =
                refreshTokenGenerator.hash(originalRawToken);

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByHash(originalTokenHash);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);

        assertThat(readTimestamp(
                originalToken,
                "consumed_at"
        )).isNull();

        mutableClock.advance(Duration.ofDays(10));

        Instant rotationTime = mutableClock.instant();

        var result = performRefreshRequest(originalRawToken)
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ))
                .andExpect(header().string(
                        HttpHeaders.CACHE_CONTROL,
                        "no-store"
                ))
                .andExpect(header().string(
                        HttpHeaders.PRAGMA,
                        "no-cache"
                ))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshTokenExpiresAt").isString())
                .andExpect(jsonPath("$.sessionExpiresAt").isString())
                .andExpect(jsonPath("$.tokenHash").doesNotExist())
                .andExpect(jsonPath("$.sessionId").doesNotExist())
                .andReturn();

        assertThat(result.getRequest().getSession(false))
                .isNull();

        var response = objectMapper.readTree(
                result.getResponse().getContentAsString()
        );

        assertThat(response.size()).isEqualTo(6);

        String accessToken =
                response.get("accessToken").asText();

        String replacementRawToken =
                response.get("refreshToken").asText();

        Instant refreshTokenExpiresAt = Instant.parse(
                response.get("refreshTokenExpiresAt").asText()
        );

        Instant sessionExpiresAt = Instant.parse(
                response.get("sessionExpiresAt").asText()
        );

        assertThat(replacementRawToken)
                .hasSize(43)
                .matches("[A-Za-z0-9_-]{43}")
                .isNotEqualTo(originalRawToken);

        assertThat(refreshTokenExpiresAt)
                .isEqualTo(rotationTime.plus(REFRESH_TOKEN_TTL))
                .isBeforeOrEqualTo(sessionExpiresAt);

        assertThat(sessionExpiresAt)
                .isEqualTo(issuance.sessionExpiresAt());

        Jwt decoded = jwtDecoder.decode(accessToken);

        assertThat(decoded.getSubject())
                .isEqualTo(userId.toString());

        assertThat(decoded.getClaimAsString("iss"))
                .isEqualTo(jwtProperties.issuer());

        assertThat(decoded.getAudience())
                .containsExactly(jwtProperties.audience());

        assertThat(decoded.getHeaders().get("alg"))
                .isEqualTo("HS256");

        assertThat(Duration.between(
                decoded.getIssuedAt(),
                decoded.getExpiresAt()
        )).isEqualTo(jwtProperties.accessTokenTtl());

        mockMvc.perform(
                        get("/api/v1/test/refresh-principal")
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + accessToken
                                )
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId")
                        .value(userId.toString()))
                .andExpect(authenticatedResult -> assertThat(
                        authenticatedResult.getRequest()
                                .getSession(false)
                ).isNull());

        String replacementTokenHash =
                refreshTokenGenerator.hash(replacementRawToken);

        assertThat(replacementTokenHash)
                .isNotEqualTo(originalTokenHash);

        Map<String, Object> consumedToken =
                findTokenByHash(originalTokenHash);

        Map<String, Object> replacementToken =
                findTokenByHash(replacementTokenHash);

        assertThat(consumedToken.get("id"))
                .isEqualTo(originalToken.get("id"));

        assertThat(readTimestamp(
                consumedToken,
                "consumed_at"
        )).isEqualTo(rotationTime);

        assertThat(readTimestamp(
                consumedToken,
                "expires_at"
        )).isEqualTo(issuance.refreshTokenExpiresAt());

        assertThat(replacementToken.get("id"))
                .isNotNull()
                .isNotEqualTo(originalToken.get("id"));

        assertThat(replacementToken.get("session_id"))
                .isEqualTo(sessionId);

        assertThat(replacementToken.get("token_hash"))
                .isEqualTo(replacementTokenHash)
                .isNotEqualTo(replacementRawToken);

        assertThat(readTimestamp(
                replacementToken,
                "created_at"
        )).isEqualTo(rotationTime);

        assertThat(readTimestamp(
                replacementToken,
                "expires_at"
        )).isEqualTo(refreshTokenExpiresAt);

        assertThat(readTimestamp(
                replacementToken,
                "consumed_at"
        )).isNull();

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(2L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }


    @Test
    void refresh_withoutRequestBody_returns400()
            throws Exception {

        mockMvc.perform(
                        post(REFRESH_URL)
                                .contentType(MediaType.APPLICATION_JSON)
                )
                .andExpect(status().isBadRequest());
    }


    @Test
    void refresh_withMalformedJson_returns400()
            throws Exception {

        performRawRefreshRequest(
                "{\"refreshToken\":"
        ).andExpect(status().isBadRequest());
    }


    @ParameterizedTest
    @ValueSource(strings = {
            "{\"refreshToken\":1111111111111111111111111111111111111111112}",
            "{\"refreshToken\":true}",
            "{\"refreshToken\":{}}",
            "{\"refreshToken\":[]}"
    })
    void refresh_withIncorrectTokenFieldType_returns400(
            String requestBody
    ) throws Exception {

        performRawRefreshRequest(requestBody)
                .andExpect(status().isBadRequest());
    }


    @Test
    void refresh_withUnsupportedContentType_returns415()
            throws Exception {

        mockMvc.perform(
                        post(REFRESH_URL)
                                .contentType(MediaType.TEXT_PLAIN)
                                .content("A".repeat(43))
                )
                .andExpect(status().isUnsupportedMediaType());
    }


    @Test
    void refresh_withUnknownToken_returns401()
            throws Exception {

        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String existingTokenHash = refreshTokenGenerator.hash(
                issuance.rawRefreshToken()
        );

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByHash(existingTokenHash);

        String unknownRawToken =
                refreshTokenGenerator.generate();

        String unknownTokenHash =
                refreshTokenGenerator.hash(unknownRawToken);

        assertThat(unknownTokenHash)
                .isNotEqualTo(existingTokenHash);

        long unknownTokenCount = jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM auth_refresh_tokens
                        WHERE token_hash = :tokenHash
                        """)
                .param("tokenHash", unknownTokenHash)
                .query(Long.class)
                .single();

        assertThat(unknownTokenCount).isZero();

        expectInvalidRefreshToken(
                performRefreshRequest(unknownRawToken)
        );

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByHash(existingTokenHash))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }


    @Test
    void refresh_withExpiredToken_returns401WithoutRevocation()
            throws Exception {

        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String rawToken = issuance.rawRefreshToken();

        String tokenHash =
                refreshTokenGenerator.hash(rawToken);

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByHash(tokenHash);

        mutableClock.setInstant(
                issuance.refreshTokenExpiresAt()
        );

        assertThat(issuance.sessionExpiresAt())
                .isAfter(mutableClock.instant());

        expectInvalidRefreshToken(
                performRefreshRequest(rawToken)
        );

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByHash(tokenHash))
                .isEqualTo(originalToken);

        assertThat(readTimestamp(
                findSession(sessionId),
                "revoked_at"
        )).isNull();

        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }


    @Test
    void refresh_withExpiredSession_returns401()
            throws Exception {

        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String rawToken = issuance.rawRefreshToken();

        String tokenHash =
                refreshTokenGenerator.hash(rawToken);

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByHash(tokenHash);

        mutableClock.setInstant(
                issuance.sessionExpiresAt()
        );

        expectInvalidRefreshToken(
                performRefreshRequest(rawToken)
        );

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByHash(tokenHash))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }


    @Test
    void refresh_whenTokenIsReused_revokesSessionAndRejectsReplacement()
            throws Exception {

        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String originalRawToken =
                issuance.rawRefreshToken();

        String originalTokenHash =
                refreshTokenGenerator.hash(originalRawToken);

        mutableClock.advance(Duration.ofDays(10));

        String responseBody =
                performRefreshRequest(originalRawToken)
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        String replacementRawToken = objectMapper
                .readTree(responseBody)
                .get("refreshToken")
                .asText();

        String replacementTokenHash =
                refreshTokenGenerator.hash(replacementRawToken);

        Map<String, Object> originalToken =
                findTokenByHash(originalTokenHash);

        Map<String, Object> replacementToken =
                findTokenByHash(replacementTokenHash);

        assertThat(readTimestamp(
                originalToken,
                "consumed_at"
        )).isEqualTo(mutableClock.instant());

        assertThat(readTimestamp(
                replacementToken,
                "consumed_at"
        )).isNull();

        assertThat(readTimestamp(
                findSession(sessionId),
                "revoked_at"
        )).isNull();

        mutableClock.advance(Duration.ofDays(5));

        Instant reuseTime = mutableClock.instant();

        expectInvalidRefreshToken(
                performRefreshRequest(originalRawToken)
        );

        Map<String, Object> revokedSession =
                findSession(sessionId);

        assertThat(readTimestamp(
                revokedSession,
                "revoked_at"
        )).isEqualTo(reuseTime);

        assertThat(readTimestamp(
                replacementToken,
                "expires_at"
        )).isAfter(mutableClock.instant());

        mutableClock.advance(Duration.ofDays(1));

        expectInvalidRefreshToken(
                performRefreshRequest(replacementRawToken)
        );

        assertThat(findSession(sessionId))
                .isEqualTo(revokedSession);

        assertThat(findTokenByHash(originalTokenHash))
                .isEqualTo(originalToken);

        assertThat(findTokenByHash(replacementTokenHash))
                .isEqualTo(replacementToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(2L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }


    @Test
    void refresh_withExpiredBearerToken_returns401WithoutRotation()
            throws Exception {

        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String rawToken = issuance.rawRefreshToken();

        String tokenHash =
                refreshTokenGenerator.hash(rawToken);

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByHash(tokenHash);

        String expiredAccessToken =
                generateExpiredAccessToken(userId);

        String requestBody = objectMapper.writeValueAsString(
                new RefreshRequest(rawToken)
        );

        mockMvc.perform(
                        post(REFRESH_URL)
                                .contentType(MediaType.APPLICATION_JSON)
                                .header(
                                        HttpHeaders.AUTHORIZATION,
                                        "Bearer " + expiredAccessToken
                                )
                                .content(requestBody)
                )
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code")
                        .value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message")
                        .value("Authentication is required"))
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(jsonPath("$.refreshToken").doesNotExist());

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByHash(tokenHash))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void refresh_whenJwtGenerationFails_preservesOriginalTokenAndAllowsRecovery()
            throws Exception {

        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String originalRawToken =
                issuance.rawRefreshToken();

        String originalTokenHash =
                refreshTokenGenerator.hash(originalRawToken);

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByHash(originalTokenHash);

        assertThat(readTimestamp(
                originalSession,
                "revoked_at"
        )).isNull();

        assertThat(readTimestamp(
                originalToken,
                "consumed_at"
        )).isNull();

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);

        mutableClock.advance(Duration.ofDays(10));

        IllegalStateException failure =
                new IllegalStateException(
                        "Simulated JWT generation failure"
                );

        doThrow(failure)
                .when(jwtTokenService)
                .generateAccessToken(userId);

        try {
            assertThatThrownBy(() ->
                    performRefreshRequest(originalRawToken)
            )
                    .isInstanceOf(ServletException.class)
                    .hasRootCause(failure);

            assertThat(findSession(sessionId))
                    .isEqualTo(originalSession);

            assertThat(findTokenByHash(originalTokenHash))
                    .isEqualTo(originalToken);

            assertThat(countSessions(userId)).isEqualTo(1L);
            assertThat(countTokens(sessionId)).isEqualTo(1L);
            assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
        } finally {
            doCallRealMethod()
                    .when(jwtTokenService)
                    .generateAccessToken(userId);
        }

        mutableClock.advance(Duration.ofDays(1));

        Instant successfulRotationTime =
                mutableClock.instant();

        String responseBody =
                performRefreshRequest(originalRawToken)
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.accessToken").isNotEmpty())
                        .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        var response = objectMapper.readTree(responseBody);

        String replacementRawToken =
                response.get("refreshToken").asText();

        String replacementTokenHash =
                refreshTokenGenerator.hash(replacementRawToken);

        assertThat(replacementRawToken)
                .isNotEqualTo(originalRawToken);

        assertThat(replacementTokenHash)
                .isNotEqualTo(originalTokenHash);

        Jwt decoded = jwtDecoder.decode(
                response.get("accessToken").asText()
        );

        assertThat(decoded.getSubject())
                .isEqualTo(userId.toString());

        Map<String, Object> consumedToken =
                findTokenByHash(originalTokenHash);

        Map<String, Object> replacementToken =
                findTokenByHash(replacementTokenHash);

        assertThat(readTimestamp(
                consumedToken,
                "consumed_at"
        )).isEqualTo(successfulRotationTime);

        assertThat(replacementToken.get("session_id"))
                .isEqualTo(sessionId);

        assertThat(readTimestamp(
                replacementToken,
                "created_at"
        )).isEqualTo(successfulRotationTime);

        assertThat(readTimestamp(
                replacementToken,
                "expires_at"
        )).isEqualTo(
                successfulRotationTime.plus(REFRESH_TOKEN_TTL)
        );

        assertThat(readTimestamp(
                replacementToken,
                "consumed_at"
        )).isNull();

        assertThat(Instant.parse(
                response.get("sessionExpiresAt").asText()
        )).isEqualTo(issuance.sessionExpiresAt());

        assertThat(Instant.parse(
                response.get("refreshTokenExpiresAt").asText()
        )).isEqualTo(
                successfulRotationTime.plus(REFRESH_TOKEN_TTL)
        );

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(2L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }


}
