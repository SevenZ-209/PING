package com.ping.backend.service;

import com.ping.backend.dto.auth.LogoutRequest;
import com.ping.backend.dto.auth.RefreshTokenIssuanceResult;
import com.ping.backend.dto.auth.RefreshTokenRotationResult;
import com.ping.backend.exception.InvalidRefreshTokenException;
import com.ping.backend.repository.AuthSessionRepository;
import com.ping.backend.security.RefreshTokenGenerator;
import com.ping.backend.support.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "auth.refresh-token-ttl=30d",
        "auth.session-ttl=90d",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-timeout=5000",
        "spring.datasource.hikari.connection-init-sql=SET statement_timeout = '15s'"
})
@Import(
        LogoutConcurrencyIntegrationTest
                .ClockConfiguration.class
)
@Execution(ExecutionMode.SAME_THREAD)
class LogoutConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-01-01T00:00:00Z");

    private static final long TIMEOUT_SECONDS = 20L;

    private static final long LOCK_OBSERVATION_TIMEOUT_SECONDS = 10L;

    private static final long LOCK_POLL_INTERVAL_MILLIS = 50L;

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
    private RefreshTokenIssuanceService issuanceService;

    @Autowired
    private RefreshTokenRotationService rotationService;

    @Autowired
    private LogoutTransactionService logoutTransactionService;

    @Autowired
    private LogoutService logoutService;

    @Autowired
    private AuthSessionRepository authSessionRepository;

    @MockitoSpyBean
    private RefreshTokenGenerator refreshTokenGenerator;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock mutableClock;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private ExecutorService executorService;

    private final List<UUID> createdUserIds =
            new ArrayList<>();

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

    private Map<String, Object> findTokenByHash(
            String tokenHash
    ) {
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

    private void cleanupTestData() {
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

    private void awaitLatch(
            CountDownLatch latch,
            String description
    ) {
        try {
            assertThat(latch.await(
                    TIMEOUT_SECONDS,
                    TimeUnit.SECONDS
            ))
                    .as(description)
                    .isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Interrupted while waiting: " + description,
                    exception
            );
        }
    }

    private <T> Future<T> submitTask(Callable<T> task) {
        return executorService.submit(task);
    }

    private <T> T awaitResult(
            Future<T> future,
            String description
    ) {
        try {
            return future.get(
                    TIMEOUT_SECONDS,
                    TimeUnit.SECONDS
            );
        } catch (TimeoutException exception) {
            future.cancel(true);

            throw new AssertionError(
                    "Worker timed out: " + description,
                    exception
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            future.cancel(true);

            throw new IllegalStateException(
                    "Interrupted while waiting: " + description,
                    exception
            );
        } catch (ExecutionException exception) {
            Throwable cause = exception.getCause();

            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }

            if (cause instanceof Error error) {
                throw error;
            }

            throw new IllegalStateException(
                    "Worker execution failed: " + description,
                    cause
            );
        }
    }

    private int currentBackendPid() {
        assertThat(
                TransactionSynchronizationManager
                        .isActualTransactionActive()
        )
                .as("Backend PID must be captured inside an active transaction")
                .isTrue();

        return jdbcClient.sql("SELECT pg_backend_pid()")
                .query(Integer.class)
                .single();
    }

    private List<Integer> findBlockedBackendPids(
            int blockerPid
    ) {
        return jdbcClient.sql("""
            SELECT activity.pid
            FROM pg_stat_activity activity
            WHERE activity.datname = current_database()
              AND :blockerPid = ANY(
                  pg_blocking_pids(activity.pid)
              )
            """)
                .param("blockerPid", blockerPid)
                .query(Integer.class)
                .list();
    }

    private List<Integer> awaitBlockedBackends(
            int blockerPid,
            int expectedBlockedCount
    ) {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(
                LOCK_OBSERVATION_TIMEOUT_SECONDS
        );

        List<Integer> blockedPids;

        do {
            blockedPids = findBlockedBackendPids(blockerPid);

            if (blockedPids.size() >= expectedBlockedCount) {
                return blockedPids;
            }

            try {
                TimeUnit.MILLISECONDS.sleep(
                        LOCK_POLL_INTERVAL_MILLIS
                );
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();

                throw new IllegalStateException(
                        "Interrupted while observing database locks",
                        exception
                );
            }
        } while (System.nanoTime() - deadline < 0);

        throw new AssertionError(
                "Expected at least " + expectedBlockedCount
                        + " blocked backend(s) for PID "
                        + blockerPid
                        + ", but observed "
                        + blockedPids
        );
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        if (executorService != null) {
            executorService.shutdownNow();

            assertThat(executorService.awaitTermination(
                    TIMEOUT_SECONDS,
                    TimeUnit.SECONDS
            ))
                    .as("All worker threads must terminate before database cleanup")
                    .isTrue();
        }

        cleanupTestData();
    }

    @BeforeEach
    void setUp() {
        mutableClock.setInstant(INITIAL_TIME);

        executorService =
                Executors.newFixedThreadPool(2);
    }

    private void logout(String rawToken) {
        logoutService.logout(new LogoutRequest(rawToken));
    }

    private String hash(String rawToken) {
        return refreshTokenGenerator.hash(rawToken);
    }

    private void assertSessionRevokedAt(UUID sessionId, Instant expectedTime) {
        assertThat(readTimestamp(findSession(sessionId), "revoked_at"))
                .isEqualTo(expectedTime);
    }

    private void assertRefreshRejected(String rawToken) {
        assertThatThrownBy(() -> rotationService.rotate(rawToken))
                .isInstanceOf(InvalidRefreshTokenException.class)
                .hasMessage("Invalid or expired refresh token");
    }

    private void assertUnchangedToken(String rawToken, Map<String, Object> expected) {
        assertThat(findTokenByHash(hash(rawToken))).isEqualTo(expected);
    }

    private record LockGate(
            CountDownLatch acquired,
            CountDownLatch release,
            AtomicInteger backendPid
    ) {
        private LockGate() {
            this(new CountDownLatch(1), new CountDownLatch(1), new AtomicInteger());
        }
    }

    private Future<Void> holdLogoutBeforeCommit(String tokenHash, LockGate gate) {
        return submitTask(() -> {
            TransactionTemplate template = new TransactionTemplate(transactionManager);

            template.executeWithoutResult(status -> {
                gate.backendPid().set(currentBackendPid());
                logoutTransactionService.logout(tokenHash);
                gate.acquired().countDown();
                awaitLatch(gate.release(), "Logout transaction must receive release signal");
            });

            return null;
        });
    }

    private void awaitGate(LockGate gate) {
        awaitLatch(gate.acquired(), "First transaction must hold session lock");
        assertThat(gate.backendPid().get()).isPositive();
    }

    private void assertBlocked(LockGate gate, Future<?> first, Future<?> second) {
        assertThat(awaitBlockedBackends(gate.backendPid().get(), 1))
                .hasSize(1)
                .doesNotContain(gate.backendPid().get());
        assertThat(first.isDone()).isFalse();
        assertThat(second.isDone()).isFalse();
    }

    private Future<Void> submitLogout(String rawToken) {
        return submitTask(() -> {
            logout(rawToken);
            return null;
        });
    }

    @Test
    void logout_whenItAcquiresLockBeforeRefresh_revokesSessionAndRejectsRotation() {
        UUID userId = createUser();
        RefreshTokenIssuanceResult issuance = issueRefreshToken(userId);
        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();
        String tokenHash = hash(rawToken);
        Map<String, Object> originalSession = findSession(sessionId);
        Map<String, Object> originalToken = findTokenByHash(tokenHash);

        mutableClock.advance(Duration.ofDays(10));
        Instant logoutTime = mutableClock.instant();

        LockGate gate = new LockGate();
        Future<Void> logoutRequest = holdLogoutBeforeCommit(tokenHash, gate);
        Future<RefreshTokenRotationResult> refreshRequest;

        try {
            awaitGate(gate);
            refreshRequest = submitTask(() -> rotationService.rotate(rawToken));
            assertBlocked(gate, logoutRequest, refreshRequest);
            assertThat(findSession(sessionId)).isEqualTo(originalSession);
            assertUnchangedToken(rawToken, originalToken);
        } finally {
            gate.release().countDown();
        }

        awaitResult(logoutRequest, "Logout completion");
        assertThatThrownBy(() -> awaitResult(refreshRequest, "Refresh after logout"))
                .isInstanceOf(InvalidRefreshTokenException.class)
                .hasMessage("Invalid or expired refresh token");

        assertSessionRevokedAt(sessionId, logoutTime);
        assertUnchangedToken(rawToken, originalToken);
        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_whenRefreshAcquiresLockFirst_revokesSessionAndInvalidatesReplacement() {
        UUID userId = createUser();
        RefreshTokenIssuanceResult issuance = issueRefreshToken(userId);
        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();
        String tokenHash = hash(rawToken);
        mutableClock.advance(Duration.ofDays(10));
        Instant rotationTime = mutableClock.instant();

        LockGate gate = new LockGate();
        AtomicInteger generationCalls = new AtomicInteger();

        doAnswer(invocation -> {
            if (generationCalls.incrementAndGet() == 1) {
                gate.backendPid().set(currentBackendPid());
                gate.acquired().countDown();
                awaitLatch(gate.release(), "Rotation must receive release signal");
            }
            return invocation.callRealMethod();
        }).when(refreshTokenGenerator).generate();

        Future<RefreshTokenRotationResult> refreshRequest =
                submitTask(() -> rotationService.rotate(rawToken));
        Future<Void> logoutRequest;

        try {
            awaitGate(gate);
            logoutRequest = submitLogout(rawToken);
            assertBlocked(gate, refreshRequest, logoutRequest);
            assertThat(readTimestamp(findTokenByHash(tokenHash), "consumed_at")).isNull();
            assertThat(countTokens(sessionId)).isEqualTo(1L);
        } finally {
            gate.release().countDown();
        }

        RefreshTokenRotationResult rotation = awaitResult(refreshRequest, "Rotation completion");
        awaitResult(logoutRequest, "Logout after rotation");

        assertThat(rotation.userId()).isEqualTo(userId);
        assertThat(rotation.sessionId()).isEqualTo(sessionId);
        String replacementRawToken = rotation.rawRefreshToken();
        assertThat(replacementRawToken).isNotEqualTo(rawToken);
        Map<String, Object> originalToken = findTokenByHash(tokenHash);
        Map<String, Object> replacementToken = findTokenByHash(hash(replacementRawToken));
        assertThat(readTimestamp(originalToken, "consumed_at")).isEqualTo(rotationTime);
        assertThat(replacementToken.get("session_id")).isEqualTo(sessionId);
        assertThat(readTimestamp(replacementToken, "created_at")).isEqualTo(rotationTime);
        assertThat(readTimestamp(replacementToken, "consumed_at")).isNull();
        assertSessionRevokedAt(sessionId, rotationTime);
        assertRefreshRejected(replacementRawToken);
        assertUnchangedToken(rawToken, originalToken);
        assertUnchangedToken(replacementRawToken, replacementToken);
        assertThat(generationCalls.get()).isEqualTo(1);
        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(2L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }

    @Test
    void logout_whenTwoRequestsRunConcurrently_preservesFirstRevocationTimestamp() {
        UUID userId = createUser();
        RefreshTokenIssuanceResult issuance = issueRefreshToken(userId);
        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();
        String tokenHash = hash(rawToken);
        Map<String, Object> originalToken = findTokenByHash(tokenHash);
        mutableClock.advance(Duration.ofDays(5));
        Instant firstLogoutTime = mutableClock.instant();

        LockGate gate = new LockGate();
        Future<Void> firstRequest = holdLogoutBeforeCommit(tokenHash, gate);
        Future<Void> secondRequest;

        try {
            awaitGate(gate);
            secondRequest = submitLogout(rawToken);
            assertBlocked(gate, firstRequest, secondRequest);
            mutableClock.advance(Duration.ofDays(1));
            assertThat(mutableClock.instant()).isAfter(firstLogoutTime);
        } finally {
            gate.release().countDown();
        }

        awaitResult(firstRequest, "First logout completion");
        awaitResult(secondRequest, "Second logout completion");
        assertSessionRevokedAt(sessionId, firstLogoutTime);
        assertUnchangedToken(rawToken, originalToken);
        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
        assertRefreshRejected(rawToken);
    }

    @Test
    void logoutAndRefresh_onDifferentSessions_executeIndependently() {
        UUID userId = createUser();
        RefreshTokenIssuanceResult firstIssuance = issueRefreshToken(userId);
        RefreshTokenIssuanceResult secondIssuance = issueRefreshToken(userId);
        UUID firstSessionId = firstIssuance.sessionId();
        UUID secondSessionId = secondIssuance.sessionId();
        assertThat(firstSessionId).isNotEqualTo(secondSessionId);
        String firstRawToken = firstIssuance.rawRefreshToken();
        String secondRawToken = secondIssuance.rawRefreshToken();
        Map<String, Object> firstOriginalSession = findSession(firstSessionId);
        Map<String, Object> secondOriginalSession = findSession(secondSessionId);
        Map<String, Object> firstOriginalToken = findTokenByHash(hash(firstRawToken));
        mutableClock.advance(Duration.ofDays(10));
        Instant operationTime = mutableClock.instant();

        LockGate gate = new LockGate();
        Future<Void> logoutRequest = holdLogoutBeforeCommit(hash(firstRawToken), gate);
        RefreshTokenRotationResult rotation;

        try {
            awaitGate(gate);
            Future<RefreshTokenRotationResult> refreshRequest =
                    submitTask(() -> rotationService.rotate(secondRawToken));
            rotation = awaitResult(refreshRequest, "Independent session rotation before logout commit");
            assertThat(logoutRequest.isDone()).isFalse();
            assertThat(rotation.userId()).isEqualTo(userId);
            assertThat(rotation.sessionId()).isEqualTo(secondSessionId);
            assertThat(findSession(firstSessionId)).isEqualTo(firstOriginalSession);
            assertUnchangedToken(firstRawToken, firstOriginalToken);
            assertThat(countTokens(firstSessionId)).isEqualTo(1L);
            assertThat(countTokens(secondSessionId)).isEqualTo(2L);
        } finally {
            gate.release().countDown();
        }

        awaitResult(logoutRequest, "Independent logout completion");
        assertSessionRevokedAt(firstSessionId, operationTime);
        assertThat(findSession(secondSessionId)).isEqualTo(secondOriginalSession);
        assertUnchangedToken(firstRawToken, firstOriginalToken);
        assertThat(readTimestamp(findTokenByHash(hash(secondRawToken)), "consumed_at"))
                .isEqualTo(operationTime);
        Map<String, Object> replacementToken = findTokenByHash(hash(rotation.rawRefreshToken()));
        assertThat(replacementToken.get("session_id")).isEqualTo(secondSessionId);
        assertThat(readTimestamp(replacementToken, "consumed_at")).isNull();
        assertThat(countSessions(userId)).isEqualTo(2L);
        assertThat(countTokens(firstSessionId)).isEqualTo(1L);
        assertThat(countTokens(secondSessionId)).isEqualTo(2L);
        assertThat(countUnconsumedTokens(firstSessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(secondSessionId)).isEqualTo(1L);
        assertRefreshRejected(firstRawToken);
    }

    @Test
    void logout_whenTokenExpiresWhileWaitingForLock_doesNotRevokeSession() {
        UUID userId = createUser();
        RefreshTokenIssuanceResult issuance = issueRefreshToken(userId);
        UUID sessionId = issuance.sessionId();
        String rawToken = issuance.rawRefreshToken();
        Instant tokenExpiration = issuance.refreshTokenExpiresAt();
        mutableClock.setInstant(tokenExpiration.minusSeconds(1));
        Map<String, Object> originalSession = findSession(sessionId);
        Map<String, Object> originalToken = findTokenByHash(hash(rawToken));
        assertThat(readTimestamp(originalToken, "expires_at")).isAfter(mutableClock.instant());
        assertThat(readTimestamp(originalToken, "consumed_at")).isNull();
        assertThat(readTimestamp(originalSession, "revoked_at")).isNull();

        LockGate gate = new LockGate();
        Future<Integer> lockOwner = submitTask(() -> {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            return template.execute(status -> {
                int pid = currentBackendPid();
                gate.backendPid().set(pid);
                assertThat(authSessionRepository.findByIdForUpdate(sessionId)).isPresent();
                gate.acquired().countDown();
                awaitLatch(gate.release(), "Session lock owner must receive release signal");
                return pid;
            });
        });

        Future<Void> logoutRequest;
        try {
            awaitGate(gate);
            logoutRequest = submitLogout(rawToken);
            assertBlocked(gate, lockOwner, logoutRequest);
            mutableClock.advance(Duration.ofSeconds(1));
            assertThat(mutableClock.instant()).isEqualTo(tokenExpiration);
            assertThat(issuance.sessionExpiresAt()).isAfter(mutableClock.instant());
        } finally {
            gate.release().countDown();
        }

        assertThat(awaitResult(lockOwner, "Lock owner completion")).isEqualTo(gate.backendPid().get());
        awaitResult(logoutRequest, "Logout after token expiration");
        assertThat(findSession(sessionId)).isEqualTo(originalSession);
        assertUnchangedToken(rawToken, originalToken);
        assertThat(countSessions(userId)).isEqualTo(1L);
        assertThat(countTokens(sessionId)).isEqualTo(1L);
        assertThat(countUnconsumedTokens(sessionId)).isEqualTo(1L);
    }
}
