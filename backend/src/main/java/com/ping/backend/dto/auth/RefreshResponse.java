package com.ping.backend.dto.auth;

import java.time.Instant;

public record RefreshResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        String refreshToken,
        Instant refreshTokenExpiresAt,
        Instant sessionExpiresAt
) {

    @Override
    public String toString() {
        return "RefreshResponse[accessToken=REDACTED"
                + ", tokenType=" + tokenType
                + ", expiresIn=" + expiresIn
                + ", refreshToken=REDACTED"
                + ", refreshTokenExpiresAt=" + refreshTokenExpiresAt
                + ", sessionExpiresAt=" + sessionExpiresAt
                + "]";
    }
}
