
package com.ping.backend.service;

import com.ping.backend.dto.auth.LogoutRequest;
import com.ping.backend.dto.auth.RefreshTokenIssuanceResult;
import com.ping.backend.dto.auth.RefreshTokenRotationResult;
import com.ping.backend.exception.InvalidRefreshTokenException;
import com.ping.backend.security.RefreshTokenGenerator;
import com.ping.backend.support.MutableClock;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
@Import(
        LogoutServiceIntegrationTest.ClockConfiguration.class
)
class LogoutServiceIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-01-01T00:00:00Z");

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
    private LogoutService logoutService;

    @Autowired
    private RefreshTokenIssuanceService issuanceService;

    @Autowired
    private RefreshTokenRotationService rotationService;

    @Autowired
    private RefreshTokenGenerator refreshTokenGenerator;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock mutableClock;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetClock() {
        mutableClock.setInstant(INITIAL_TIME);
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

    private RefreshTokenIssuanceResult issueRefreshToken(
            UUID userId
    ) {
        return issuanceService.issue(userId);
    }

    private void logout(String rawToken) {
        logoutService.logout(
                new LogoutRequest(rawToken)
        );
    }

    private Map<String, Object> findSession(UUID sessionId) {
        return jdbcClient.sql("""
                SELECT *
                FROM auth_sessions
                WHERE id = :sessionId
                """)
                .param("sessionId", sessionId)
                .query()
                .singleRow();
    }

    private Map<String, Object> findTokenByRawToken(
            String rawToken
    ) {
        String tokenHash =
                refreshTokenGenerator.hash(rawToken);

        return jdbcClient.sql("""
                SELECT *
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

    private void assertSessionRevokedAt(
            UUID sessionId,
            Instant expectedTime
    ) {
        assertThat(readTimestamp(
                findSession(sessionId),
                "revoked_at"
        )).isEqualTo(expectedTime);
    }

    private void assertSessionNotRevoked(UUID sessionId) {
        assertThat(readTimestamp(
                findSession(sessionId),
                "revoked_at"
        )).isNull();
    }

    private void assertRefreshRejected(String rawToken) {
        assertThatThrownBy(() ->
                rotationService.rotate(rawToken)
        ).isInstanceOf(InvalidRefreshTokenException.class);
    }

    @Test
    void logout_withValidToken_persistsSessionRevocation() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByRawToken(rawToken);

        assertSessionNotRevoked(sessionId);

        mutableClock.advance(Duration.ofDays(10));

        Instant logoutTime = mutableClock.instant();

        logout(rawToken);

        assertSessionRevokedAt(sessionId, logoutTime);

        assertThat(findSession(sessionId))
                .containsAllEntriesOf(
                        originalSession.entrySet()
                                .stream()
                                .filter(entry ->
                                        !entry.getKey()
                                                .equals("revoked_at")
                                )
                                .collect(
                                        java.util.stream.Collectors.toMap(
                                                Map.Entry::getKey,
                                                entry -> java.util.Optional
                                                        .ofNullable(entry.getValue())
                                        )
                                )
                                .entrySet()
                                .stream()
                                .collect(
                                        java.util.HashMap::new,
                                        (map, entry) -> map.put(
                                                entry.getKey(),
                                                entry.getValue().orElse(null)
                                        ),
                                        java.util.HashMap::putAll
                                )
                );

        assertThat(findTokenByRawToken(rawToken))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);

        assertRefreshRejected(rawToken);
    }

    @Test
    void logout_whenRepeated_preservesOriginalRevocationTimestamp() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();

        mutableClock.advance(Duration.ofDays(5));

        Instant firstLogoutTime = mutableClock.instant();

        logout(rawToken);

        assertSessionRevokedAt(
                sessionId,
                firstLogoutTime
        );

        Map<String, Object> revokedSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByRawToken(rawToken);

        mutableClock.advance(Duration.ofDays(3));

        logout(rawToken);

        assertSessionRevokedAt(
                sessionId,
                firstLogoutTime
        );

        assertThat(findSession(sessionId))
                .isEqualTo(revokedSession);

        assertThat(findTokenByRawToken(rawToken))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_withMultipleSessions_revokesOnlyTargetedSession() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult firstIssuance =
                issueRefreshToken(userId);

        RefreshTokenIssuanceResult secondIssuance =
                issueRefreshToken(userId);

        UUID firstSessionId = firstIssuance.sessionId();
        UUID secondSessionId = secondIssuance.sessionId();

        assertThat(firstSessionId)
                .isNotEqualTo(secondSessionId);

        Map<String, Object> secondSession =
                findSession(secondSessionId);

        Map<String, Object> firstToken =
                findTokenByRawToken(
                        firstIssuance.rawRefreshToken()
                );

        Map<String, Object> secondToken =
                findTokenByRawToken(
                        secondIssuance.rawRefreshToken()
                );

        mutableClock.advance(Duration.ofDays(5));

        Instant logoutTime = mutableClock.instant();

        logout(firstIssuance.rawRefreshToken());

        assertSessionRevokedAt(
                firstSessionId,
                logoutTime
        );

        assertSessionNotRevoked(secondSessionId);

        assertThat(findSession(secondSessionId))
                .isEqualTo(secondSession);

        assertThat(findTokenByRawToken(
                firstIssuance.rawRefreshToken()
        )).isEqualTo(firstToken);

        assertThat(findTokenByRawToken(
                secondIssuance.rawRefreshToken()
        )).isEqualTo(secondToken);

        assertRefreshRejected(
                firstIssuance.rawRefreshToken()
        );

        RefreshTokenRotationResult secondRotation =
                rotationService.rotate(
                        secondIssuance.rawRefreshToken()
                );

        assertThat(secondRotation.sessionId())
                .isEqualTo(secondSessionId);

        assertThat(secondRotation.rawRefreshToken())
                .isNotEqualTo(
                        secondIssuance.rawRefreshToken()
                );

        assertSessionNotRevoked(secondSessionId);

        assertThat(countSessions(userId)).isEqualTo(2L);
        assertThat(countTokens(firstSessionId)).isEqualTo(1L);
        assertThat(countTokens(secondSessionId)).isEqualTo(2L);
    }

    @Test
    void logout_withUnknownToken_doesNotModifyExistingSessions() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByRawToken(rawToken);

        String unknownRawToken =
                refreshTokenGenerator.generate();

        String unknownTokenHash =
                refreshTokenGenerator.hash(unknownRawToken);

        long unknownTokenCount = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM auth_refresh_tokens
                WHERE token_hash = :tokenHash
                """)
                .param("tokenHash", unknownTokenHash)
                .query(Long.class)
                .single();

        assertThat(unknownTokenCount).isZero();

        logout(unknownRawToken);

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByRawToken(rawToken))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_withExpiredUnconsumedToken_doesNotRevokeActiveSession() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByRawToken(rawToken);

        mutableClock.setInstant(
                issuance.refreshTokenExpiresAt()
        );

        assertThat(issuance.sessionExpiresAt())
                .isAfter(mutableClock.instant());

        logout(rawToken);

        assertSessionNotRevoked(sessionId);

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByRawToken(rawToken))
                .isEqualTo(originalToken);

        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_withExpiredSession_doesNotModifySession() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByRawToken(rawToken);

        mutableClock.setInstant(
                issuance.sessionExpiresAt()
        );

        logout(rawToken);

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByRawToken(rawToken))
                .isEqualTo(originalToken);

        assertSessionNotRevoked(sessionId);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_withConsumedToken_revokesSessionAndRejectsReplacement() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String originalRawToken =
                issuance.rawRefreshToken();

        mutableClock.advance(Duration.ofDays(10));

        RefreshTokenRotationResult rotation =
                rotationService.rotate(originalRawToken);

        String replacementRawToken =
                rotation.rawRefreshToken();

        Map<String, Object> consumedToken =
                findTokenByRawToken(originalRawToken);

        Map<String, Object> replacementToken =
                findTokenByRawToken(replacementRawToken);

        assertThat(readTimestamp(
                consumedToken,
                "consumed_at"
        )).isEqualTo(mutableClock.instant());

        assertSessionNotRevoked(sessionId);

        mutableClock.advance(Duration.ofDays(5));

        Instant logoutTime = mutableClock.instant();

        assertThat(issuance.refreshTokenExpiresAt())
                .isAfter(logoutTime);

        logout(originalRawToken);

        assertSessionRevokedAt(
                sessionId,
                logoutTime
        );

        assertRefreshRejected(replacementRawToken);

        assertThat(findTokenByRawToken(originalRawToken))
                .isEqualTo(consumedToken);

        assertThat(findTokenByRawToken(replacementRawToken))
                .isEqualTo(replacementToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(2L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_withExpiredConsumedToken_revokesActiveSession() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();

        String originalRawToken =
                issuance.rawRefreshToken();

        mutableClock.advance(Duration.ofDays(20));

        RefreshTokenRotationResult rotation =
                rotationService.rotate(originalRawToken);

        String replacementRawToken =
                rotation.rawRefreshToken();

        Map<String, Object> consumedToken =
                findTokenByRawToken(originalRawToken);

        Map<String, Object> replacementToken =
                findTokenByRawToken(replacementRawToken);

        mutableClock.setInstant(
                issuance.refreshTokenExpiresAt()
                        .plus(Duration.ofDays(1))
        );

        Instant logoutTime = mutableClock.instant();

        assertThat(issuance.refreshTokenExpiresAt())
                .isBefore(logoutTime);

        assertThat(issuance.sessionExpiresAt())
                .isAfter(logoutTime);

        assertThat(rotation.refreshTokenExpiresAt())
                .isAfter(logoutTime);

        assertThat(readTimestamp(
                consumedToken,
                "consumed_at"
        )).isNotNull();

        assertSessionNotRevoked(sessionId);

        logout(originalRawToken);

        assertSessionRevokedAt(
                sessionId,
                logoutTime
        );

        assertRefreshRejected(replacementRawToken);

        assertThat(findTokenByRawToken(originalRawToken))
                .isEqualTo(consumedToken);

        assertThat(findTokenByRawToken(replacementRawToken))
                .isEqualTo(replacementToken);

        assertThat(countTokens(sessionId)).isEqualTo(2L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_withExistingOuterTransaction_rejectsWithoutMutation() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByRawToken(rawToken);

        mutableClock.advance(Duration.ofDays(5));

        TransactionTemplate transactionTemplate =
                new TransactionTemplate(transactionManager);

        assertThatThrownBy(() ->
                transactionTemplate.executeWithoutResult(
                        status -> logout(rawToken)
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );

        assertThat(findSession(sessionId))
                .isEqualTo(originalSession);

        assertThat(findTokenByRawToken(rawToken))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);

        logout(rawToken);

        assertSessionRevokedAt(
                sessionId,
                mutableClock.instant()
        );
    }

    @Test
    void logout_whenDatabaseUpdateFails_rollsBackAndAllowsRecovery() {
        UUID userId = createUser();

        RefreshTokenIssuanceResult issuance =
                issueRefreshToken(userId);

        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();

        Map<String, Object> originalSession =
                findSession(sessionId);

        Map<String, Object> originalToken =
                findTokenByRawToken(rawToken);

        mutableClock.advance(Duration.ofDays(10));

        String constraintName =
                "test_logout_" + UUID.randomUUID()
                        .toString()
                        .replace("-", "");

        jdbcClient.sql("""
                ALTER TABLE auth_sessions
                ADD CONSTRAINT %s
                CHECK (
                    id <> '%s'::uuid
                    OR revoked_at IS NULL
                )
                """.formatted(
                constraintName,
                sessionId
        )).update();

        try {
            assertThatThrownBy(() -> logout(rawToken))
                    .hasRootCauseInstanceOf(SQLException.class)
                    .satisfies(exception -> {
                        Throwable rootCause = exception;

                        while (rootCause.getCause() != null
                                && rootCause.getCause() != rootCause) {
                            rootCause = rootCause.getCause();
                        }

                        SQLException sqlException =
                                (SQLException) rootCause;

                        assertThat(sqlException.getSQLState())
                                .isEqualTo("23514");

                        assertThat(sqlException.getMessage())
                                .contains(constraintName);
                    });

            assertThat(findSession(sessionId))
                    .isEqualTo(originalSession);

            assertThat(findTokenByRawToken(rawToken))
                    .isEqualTo(originalToken);

            assertSessionNotRevoked(sessionId);

            assertThat(countSessions(userId)).isEqualTo(1L);
            assertThat(countTokens(sessionId)).isEqualTo(1L);

        } finally {
            jdbcClient.sql("""
                    ALTER TABLE auth_sessions
                    DROP CONSTRAINT IF EXISTS %s
                    """.formatted(
                    constraintName
            )).update();
        }

        mutableClock.advance(Duration.ofDays(1));

        Instant recoveryTime = mutableClock.instant();

        logout(rawToken);

        assertSessionRevokedAt(
                sessionId,
                recoveryTime
        );

        assertThat(findTokenByRawToken(rawToken))
                .isEqualTo(originalToken);

        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);

        assertRefreshRejected(rawToken);
    }
}
