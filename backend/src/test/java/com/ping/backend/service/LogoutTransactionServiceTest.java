
package com.ping.backend.service;

import com.ping.backend.entity.AuthSession;
import com.ping.backend.entity.RefreshToken;
import com.ping.backend.repository.AuthSessionRepository;
import com.ping.backend.repository.RefreshTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LogoutTransactionServiceTest {

    private static final UUID USER_ID = UUID.randomUUID();

    private static final UUID SESSION_ID = UUID.randomUUID();

    private static final UUID TOKEN_ID = UUID.randomUUID();

    private static final String TOKEN_HASH =
            "a".repeat(64);

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00Z");

    private static final Instant CURRENT_TIME =
            CREATED_AT.plus(Duration.ofDays(10));

    private static final Instant TOKEN_EXPIRES_AT =
            CREATED_AT.plus(Duration.ofDays(30));

    private static final Instant SESSION_EXPIRES_AT =
            CREATED_AT.plus(Duration.ofDays(90));

    @Mock
    private AuthSessionRepository authSessionRepository;

    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    @Mock
    private Clock clock;

    @InjectMocks
    private LogoutTransactionService transactionService;

    private AuthSession session;

    private RefreshToken token;

    @BeforeEach
    void setUp() {
        session = new AuthSession(
                SESSION_ID,
                USER_ID,
                CREATED_AT,
                SESSION_EXPIRES_AT
        );

        token = new RefreshToken(
                TOKEN_ID,
                SESSION_ID,
                TOKEN_HASH,
                CREATED_AT,
                TOKEN_EXPIRES_AT
        );
    }

    private void stubSessionLookup() {
        when(refreshTokenRepository
                .findSessionIdByTokenHash(TOKEN_HASH))
                .thenReturn(Optional.of(SESSION_ID));
    }

    private void stubSessionLock() {
        stubSessionLookup();

        when(authSessionRepository
                .findByIdForUpdate(SESSION_ID))
                .thenReturn(Optional.of(session));
    }

    private void stubTokenLookup() {
        stubSessionLock();

        when(refreshTokenRepository.findByTokenHash(TOKEN_HASH))
                .thenReturn(Optional.of(token));
    }

    private void stubCurrentTime(Instant now) {
        when(clock.instant()).thenReturn(now);
    }

    private void verifyLookupAndClockSequence() {
        InOrder inOrder = inOrder(
                refreshTokenRepository,
                authSessionRepository,
                clock
        );

        inOrder.verify(refreshTokenRepository)
                .findSessionIdByTokenHash(TOKEN_HASH);

        inOrder.verify(authSessionRepository)
                .findByIdForUpdate(SESSION_ID);

        inOrder.verify(refreshTokenRepository)
                .findByTokenHash(TOKEN_HASH);

        inOrder.verify(clock).instant();

        verifyNoMoreInteractions(
                refreshTokenRepository,
                authSessionRepository,
                clock
        );
    }

    @Test
    void logout_withValidToken_revokesSessionAfterLocking() {
        stubTokenLookup();

        Instant preciseTime =
                CURRENT_TIME.plusNanos(123456789);

        Instant expectedRevocationTime =
                preciseTime.truncatedTo(ChronoUnit.MICROS);

        when(clock.instant()).thenAnswer(invocation -> {
            assertThat(session.getRevokedAt()).isNull();
            return preciseTime;
        });

        transactionService.logout(TOKEN_HASH);

        assertThat(session.isRevoked()).isTrue();

        assertThat(session.getRevokedAt())
                .isEqualTo(expectedRevocationTime);

        assertThat(session.isActive(expectedRevocationTime))
                .isFalse();

        assertThat(token.getConsumedAt()).isNull();

        assertThat(token.getExpiresAt())
                .isEqualTo(TOKEN_EXPIRES_AT);

        assertThat(session.getExpiresAt())
                .isEqualTo(SESSION_EXPIRES_AT);

        verifyLookupAndClockSequence();
    }

    @Test
    void logout_withUnknownTokenHash_returnsWithoutMutation() {
        when(refreshTokenRepository
                .findSessionIdByTokenHash(TOKEN_HASH))
                .thenReturn(Optional.empty());

        transactionService.logout(TOKEN_HASH);

        assertThat(session.getRevokedAt()).isNull();
        assertThat(token.getConsumedAt()).isNull();

        verify(refreshTokenRepository)
                .findSessionIdByTokenHash(TOKEN_HASH);

        verifyNoInteractions(authSessionRepository, clock);

        verifyNoMoreInteractions(refreshTokenRepository);
    }

    @Test
    void logout_whenSessionNotFound_returnsWithoutMutation() {
        stubSessionLookup();

        when(authSessionRepository
                .findByIdForUpdate(SESSION_ID))
                .thenReturn(Optional.empty());

        transactionService.logout(TOKEN_HASH);

        assertThat(session.getRevokedAt()).isNull();
        assertThat(token.getConsumedAt()).isNull();

        InOrder inOrder = inOrder(
                refreshTokenRepository,
                authSessionRepository
        );

        inOrder.verify(refreshTokenRepository)
                .findSessionIdByTokenHash(TOKEN_HASH);

        inOrder.verify(authSessionRepository)
                .findByIdForUpdate(SESSION_ID);

        verifyNoInteractions(clock);

        verifyNoMoreInteractions(
                refreshTokenRepository,
                authSessionRepository
        );
    }

    @Test
    void logout_whenTokenNotFoundAfterLock_returnsWithoutMutation() {
        stubSessionLock();

        when(refreshTokenRepository.findByTokenHash(TOKEN_HASH))
                .thenReturn(Optional.empty());

        transactionService.logout(TOKEN_HASH);

        assertThat(session.getRevokedAt()).isNull();
        assertThat(token.getConsumedAt()).isNull();

        InOrder inOrder = inOrder(
                refreshTokenRepository,
                authSessionRepository
        );

        inOrder.verify(refreshTokenRepository)
                .findSessionIdByTokenHash(TOKEN_HASH);

        inOrder.verify(authSessionRepository)
                .findByIdForUpdate(SESSION_ID);

        inOrder.verify(refreshTokenRepository)
                .findByTokenHash(TOKEN_HASH);

        verifyNoInteractions(clock);

        verifyNoMoreInteractions(
                refreshTokenRepository,
                authSessionRepository
        );
    }

    @Test
    void logout_whenTokenBelongsToDifferentSession_returnsWithoutMutation() {
        stubSessionLock();

        RefreshToken mismatchedToken = new RefreshToken(
                TOKEN_ID,
                UUID.randomUUID(),
                TOKEN_HASH,
                CREATED_AT,
                TOKEN_EXPIRES_AT
        );

        when(refreshTokenRepository.findByTokenHash(TOKEN_HASH))
                .thenReturn(Optional.of(mismatchedToken));

        transactionService.logout(TOKEN_HASH);

        assertThat(session.getRevokedAt()).isNull();

        assertThat(mismatchedToken.getConsumedAt()).isNull();

        InOrder inOrder = inOrder(
                refreshTokenRepository,
                authSessionRepository
        );

        inOrder.verify(refreshTokenRepository)
                .findSessionIdByTokenHash(TOKEN_HASH);

        inOrder.verify(authSessionRepository)
                .findByIdForUpdate(SESSION_ID);

        inOrder.verify(refreshTokenRepository)
                .findByTokenHash(TOKEN_HASH);

        verifyNoInteractions(clock);

        verifyNoMoreInteractions(
                refreshTokenRepository,
                authSessionRepository
        );
    }

    @Test
    void logout_withExpiredSession_doesNotRevokeSession() {
        stubTokenLookup();
        stubCurrentTime(SESSION_EXPIRES_AT);

        transactionService.logout(TOKEN_HASH);

        assertThat(session.isExpired(SESSION_EXPIRES_AT))
                .isTrue();

        assertThat(session.getRevokedAt()).isNull();

        assertThat(token.getConsumedAt()).isNull();

        verifyLookupAndClockSequence();
    }

    @Test
    void logout_withRevokedSession_preservesOriginalRevocationTime() {
        Instant originalRevocationTime =
                CREATED_AT.plus(Duration.ofDays(2));

        session.revoke(originalRevocationTime);

        stubTokenLookup();
        stubCurrentTime(CURRENT_TIME);

        transactionService.logout(TOKEN_HASH);

        assertThat(session.isRevoked()).isTrue();

        assertThat(session.getRevokedAt())
                .isEqualTo(originalRevocationTime);

        assertThat(token.getConsumedAt()).isNull();

        verifyLookupAndClockSequence();
    }

    @Test
    void logout_withExpiredUnconsumedToken_doesNotRevokeSession() {
        stubTokenLookup();
        stubCurrentTime(TOKEN_EXPIRES_AT);

        transactionService.logout(TOKEN_HASH);

        assertThat(token.isExpired(TOKEN_EXPIRES_AT))
                .isTrue();

        assertThat(session.isActive(TOKEN_EXPIRES_AT))
                .isTrue();

        assertThat(session.getRevokedAt()).isNull();

        assertThat(token.getConsumedAt()).isNull();

        verifyLookupAndClockSequence();
    }

    @Test
    void logout_withConsumedUnexpiredToken_revokesSession() {
        Instant consumedAt =
                CREATED_AT.plus(Duration.ofDays(5));

        token.consume(consumedAt);

        stubTokenLookup();
        stubCurrentTime(CURRENT_TIME);

        transactionService.logout(TOKEN_HASH);

        assertThat(token.isConsumed()).isTrue();

        assertThat(token.isExpired(CURRENT_TIME))
                .isFalse();

        assertThat(session.getRevokedAt())
                .isEqualTo(CURRENT_TIME);

        assertThat(token.getConsumedAt())
                .isEqualTo(consumedAt);

        verifyLookupAndClockSequence();
    }

    @Test
    void logout_withExpiredConsumedToken_revokesActiveSession() {
        Instant consumedAt =
                CREATED_AT.plus(Duration.ofDays(5));

        Instant logoutTime =
                TOKEN_EXPIRES_AT.plus(Duration.ofDays(1));

        token.consume(consumedAt);

        stubTokenLookup();
        stubCurrentTime(logoutTime);

        assertThat(session.isActive(logoutTime)).isTrue();

        transactionService.logout(TOKEN_HASH);

        assertThat(token.isConsumed()).isTrue();

        assertThat(token.isExpired(logoutTime)).isTrue();

        assertThat(session.getRevokedAt())
                .isEqualTo(logoutTime);

        assertThat(token.getConsumedAt())
                .isEqualTo(consumedAt);

        verifyLookupAndClockSequence();
    }

    @Test
    void logout_withNullTokenHash_rejectsBeforeRepositoryLookup() {
        assertThatThrownBy(() -> transactionService.logout(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("tokenHash is required");

        verifyNoInteractions(
                refreshTokenRepository,
                authSessionRepository,
                clock
        );
    }

    @Test
    void logout_whenSessionLockFails_propagatesException() {
        stubSessionLookup();

        IllegalStateException failure =
                new IllegalStateException("Session lock failed");

        when(authSessionRepository.findByIdForUpdate(SESSION_ID))
                .thenThrow(failure);

        assertThatThrownBy(() -> transactionService.logout(TOKEN_HASH))
                .isSameAs(failure);

        assertThat(session.getRevokedAt()).isNull();

        assertThat(token.getConsumedAt()).isNull();

        InOrder inOrder = inOrder(
                refreshTokenRepository,
                authSessionRepository
        );

        inOrder.verify(refreshTokenRepository)
                .findSessionIdByTokenHash(TOKEN_HASH);

        inOrder.verify(authSessionRepository)
                .findByIdForUpdate(SESSION_ID);

        verifyNoInteractions(clock);

        verifyNoMoreInteractions(
                refreshTokenRepository,
                authSessionRepository
        );
    }
}
