package com.ping.backend.service;

import com.ping.backend.dto.auth.RefreshRequest;
import com.ping.backend.dto.auth.RefreshTokenIssuanceResult;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.support.MutableClock;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(SocialOnboardingIntegrationTest.ClockConfiguration.class)
class SocialOnboardingIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant NOW = Instant.parse(
            "2026-12-03T10:15:30.123456789Z"
    );

    private static final Instant EXPECTED_NOW = Instant.parse(
            "2026-12-03T10:15:30.123456Z"
    );

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock socialOnboardingTestClock() {
            return new MutableClock(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private SocialOnboardingService onboardingService;

    @Autowired
    private SocialOnboardingQueryService onboardingQueryService;

    @Autowired
    private RefreshTokenIssuanceService refreshTokenIssuanceService;

    @Autowired
    private RefreshService refreshService;

    @MockitoSpyBean
    private UserProfileRepository userProfileRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock clock;

    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void resetClock() {
        clock.setInstant(NOW);
    }

    @AfterEach
    void cleanup() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void completeOnboarding_verifiedAccountPersistsCanonicalDefaultsAndStatus() {
        UUID actorId = createUser(true);
        assertThat(onboardingQueryService.isOnboardingCompleted(actorId))
                .isFalse();

        onboardingService.completeOnboarding(actorId, "  Ping.User_7  ");

        ProfileRow profile = profile(actorId);
        assertThat(profile.username()).isEqualTo("ping.user_7");
        assertThat(profile.bio()).isNull();
        assertThat(profile.avatarObjectKey()).isNull();
        assertThat(profile.visibility()).isEqualTo("PRIVATE");
        assertThat(profile.createdAt()).isEqualTo(EXPECTED_NOW);
        assertThat(profile.updatedAt()).isEqualTo(EXPECTED_NOW);
        assertThat(onboardingQueryService.isOnboardingCompleted(actorId))
                .isTrue();
    }

    @Test
    void completeOnboarding_unverifiedAccountIsRejected() {
        UUID unverifiedId = createUser(false);

        assertReason(
                () -> onboardingService.completeOnboarding(
                        unverifiedId,
                        "ping.user"
                ),
                SocialOnboardingFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertThat(profileCount(unverifiedId)).isZero();
        assertThat(onboardingQueryService.isOnboardingCompleted(unverifiedId))
                .isFalse();
    }

    @Test
    void completeOnboarding_missingAccountIsRejected() {
        UUID missingId = UUID.randomUUID();
        assertReason(
                () -> onboardingService.completeOnboarding(
                        missingId,
                        "missing.user"
                ),
                SocialOnboardingFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertReason(
                () -> onboardingQueryService.isOnboardingCompleted(missingId),
                SocialOnboardingFailureReason.ACTOR_NOT_ELIGIBLE
        );
    }

    @Test
    void completeOnboarding_sameUsernameRetryPreservesAllProfileFields() {
        UUID actorId = createUser(true);
        onboardingService.completeOnboarding(actorId, "ping.user");
        Instant updatedAt = EXPECTED_NOW.plusSeconds(10);
        jdbcClient.sql("""
                UPDATE user_profiles
                SET bio = 'Existing bio',
                    avatar_object_key = 'avatars/existing.png',
                    friend_list_visibility = 'PUBLIC',
                    updated_at = :updatedAt
                WHERE user_id = :userId
                """)
                .param(
                        "updatedAt",
                        OffsetDateTime.ofInstant(updatedAt, ZoneOffset.UTC)
                )
                .param("userId", actorId)
                .update();
        ProfileRow before = profile(actorId);
        clock.setInstant(NOW.plusSeconds(60));

        onboardingService.completeOnboarding(actorId, "  PING.USER  ");

        assertThat(profile(actorId)).isEqualTo(before);
    }

    @Test
    void completeOnboarding_differentUsernameCannotOverwriteProfile() {
        UUID actorId = createUser(true);
        onboardingService.completeOnboarding(actorId, "first.user");
        ProfileRow before = profile(actorId);

        assertReason(
                () -> onboardingService.completeOnboarding(
                        actorId,
                        "second.user"
                ),
                SocialOnboardingFailureReason.ALREADY_ONBOARDED
        );

        assertThat(profile(actorId)).isEqualTo(before);
    }

    @Test
    void completeOnboarding_reservedUsernameLeavesNoProfile() {
        UUID actorId = createUser(true);

        assertReason(
                () -> onboardingService.completeOnboarding(actorId, " ADMIN "),
                SocialOnboardingFailureReason.USERNAME_RESERVED
        );

        assertThat(profileCount(actorId)).isZero();
    }

    @Test
    void completeOnboarding_realUsernameConflictIsTranslatedAfterRollback() {
        UUID ownerId = createUser(true);
        UUID losingId = createUser(true);
        onboardingService.completeOnboarding(ownerId, "shared.user");
        ProfileRow ownerBefore = profile(ownerId);

        assertThatThrownBy(() ->
                onboardingService.completeOnboarding(losingId, "SHARED.USER")
        ).isInstanceOfSatisfying(
                SocialOnboardingException.class,
                exception -> {
                    assertThat(exception.getReason()).isEqualTo(
                            SocialOnboardingFailureReason.USERNAME_TAKEN
                    );
                    PSQLException postgresFailure = postgresFailure(exception);
                    assertThat(postgresFailure.getSQLState()).isEqualTo("23505");
                    assertThat(postgresFailure.getServerErrorMessage())
                            .isNotNull();
                    assertThat(postgresFailure.getServerErrorMessage()
                            .getConstraint()).isEqualTo(
                                    "uq_user_profiles_username"
                            );
                }
        );

        assertThat(profileCount(losingId)).isZero();
        assertThat(profile(ownerId)).isEqualTo(ownerBefore);
    }

    @Test
    void completeOnboarding_flushedInsertThenFailureRollsBackCompletely() {
        UUID actorId = createUser(true);
        RuntimeException failure = new RuntimeException("controlled failure");
        doAnswer(invocation -> {
            entityManager.flush();
            entityManager.clear();
            assertThat(entityManager.find(UserProfile.class, actorId))
                    .isNotNull();
            throw failure;
        }).when(userProfileRepository).flush();

        assertThatThrownBy(() ->
                onboardingService.completeOnboarding(actorId, "rollback.user")
        ).isSameAs(failure);

        assertThat(profileCount(actorId)).isZero();
        assertThat(onboardingQueryService.isOnboardingCompleted(actorId))
                .isFalse();
    }

    @Test
    void completeOnboarding_preservesExistingAuthenticationSessionAndToken() {
        UUID actorId = createUser(true);
        RefreshTokenIssuanceResult issuance =
                refreshTokenIssuanceService.issue(actorId);
        AuthenticationState before = authenticationState(actorId);

        onboardingService.completeOnboarding(actorId, "session.user");

        assertThat(authenticationState(actorId)).isEqualTo(before);
        assertThat(refreshService.refresh(
                new RefreshRequest(issuance.rawRefreshToken())
        ).refreshToken()).isNotBlank();
    }

    private UUID createUser(boolean verified) {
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
                .param("displayName", "Synthetic User")
                .param(
                        "verifiedAt",
                        verified
                                ? OffsetDateTime.ofInstant(
                                        EXPECTED_NOW,
                                        ZoneOffset.UTC
                                )
                                : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .param(
                        "createdAt",
                        OffsetDateTime.ofInstant(
                                EXPECTED_NOW.minusSeconds(60),
                                ZoneOffset.UTC
                        )
                )
                .param(
                        "updatedAt",
                        OffsetDateTime.ofInstant(
                                EXPECTED_NOW.minusSeconds(60),
                                ZoneOffset.UTC
                        )
                )
                .update();
        createdUserIds.add(userId);
        return userId;
    }

    private ProfileRow profile(UUID userId) {
        return jdbcClient.sql("""
                SELECT username, bio, avatar_object_key,
                       friend_list_visibility, created_at, updated_at
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new ProfileRow(
                        row.getString("username"),
                        row.getString("bio"),
                        row.getString("avatar_object_key"),
                        row.getString("friend_list_visibility"),
                        row.getObject(
                                "created_at",
                                OffsetDateTime.class
                        ).toInstant(),
                        row.getObject(
                                "updated_at",
                                OffsetDateTime.class
                        ).toInstant()
                ))
                .single();
    }

    private long profileCount(UUID userId) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(Long.class)
                .single();
    }

    private AuthenticationState authenticationState(UUID userId) {
        List<Map<String, Object>> sessions = jdbcClient.sql("""
                SELECT id, user_id, created_at, expires_at,
                       revoked_at, last_used_at
                FROM auth_sessions
                WHERE user_id = :userId
                ORDER BY id
                """)
                .param("userId", userId)
                .query()
                .listOfRows();
        List<Map<String, Object>> refreshTokens = jdbcClient.sql("""
                SELECT token.id, token.session_id, token.token_hash,
                       token.created_at, token.expires_at, token.consumed_at
                FROM auth_refresh_tokens token
                JOIN auth_sessions session ON session.id = token.session_id
                WHERE session.user_id = :userId
                ORDER BY token.id
                """)
                .param("userId", userId)
                .query()
                .listOfRows();
        return new AuthenticationState(sessions, refreshTokens);
    }

    private PSQLException postgresFailure(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof PSQLException postgresException) {
                return postgresException;
            }
            current = current.getCause();
        }
        throw new AssertionError("PostgreSQL failure not found", failure);
    }

    private void assertReason(
            ThrowingCall call,
            SocialOnboardingFailureReason reason
    ) {
        assertThatThrownBy(call::invoke)
                .isInstanceOfSatisfying(
                        SocialOnboardingException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(reason)
                );
    }

    private record ProfileRow(
            String username,
            String bio,
            String avatarObjectKey,
            String visibility,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    private record AuthenticationState(
            List<Map<String, Object>> sessions,
            List<Map<String, Object>> refreshTokens
    ) {
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
