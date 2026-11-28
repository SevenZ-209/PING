
package com.ping.backend.service;

import com.ping.backend.entity.AuthSession;
import com.ping.backend.entity.RefreshToken;
import com.ping.backend.repository.AuthSessionRepository;
import com.ping.backend.repository.RefreshTokenRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class LogoutTransactionService {

    private final AuthSessionRepository authSessionRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final Clock clock;

    public LogoutTransactionService(
            AuthSessionRepository authSessionRepository,
            RefreshTokenRepository refreshTokenRepository,
            Clock clock
    ) {
        this.authSessionRepository = authSessionRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.clock = clock;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void logout(String tokenHash) {
        Objects.requireNonNull(tokenHash, "tokenHash is required");

        Optional<UUID> sessionId =
                refreshTokenRepository.findSessionIdByTokenHash(tokenHash);

        if (sessionId.isEmpty()) {
            return;
        }

        Optional<AuthSession> lockedSession =
                authSessionRepository.findByIdForUpdate(sessionId.get());

        if (lockedSession.isEmpty()) {
            return;
        }

        AuthSession session = lockedSession.get();

        Optional<RefreshToken> storedToken =
                refreshTokenRepository.findByTokenHash(tokenHash);

        if (storedToken.isEmpty()) {
            return;
        }

        RefreshToken currentToken = storedToken.get();

        if (!currentToken.getSessionId().equals(session.getId())) {
            return;
        }

        Instant now = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        if (!session.isActive(now)) {
            return;
        }

        if (!currentToken.isConsumed() && currentToken.isExpired(now)) {
            return;
        }

        session.revoke(now);
    }
}
