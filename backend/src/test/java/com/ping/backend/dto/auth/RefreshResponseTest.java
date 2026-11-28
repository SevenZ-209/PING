
package com.ping.backend.dto.auth;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class RefreshResponseTest {

    @Test
    void toString_doesNotExposeAuthenticationTokens() {
        String rawAccessToken = "sample-access-token";
        String rawRefreshToken = "A".repeat(43);

        Instant refreshTokenExpiresAt =
                Instant.parse("2026-12-01T00:00:00Z");

        Instant sessionExpiresAt =
                Instant.parse("2027-01-30T00:00:00Z");

        RefreshResponse response = new RefreshResponse(
                rawAccessToken,
                "Bearer",
                900L,
                rawRefreshToken,
                refreshTokenExpiresAt,
                sessionExpiresAt
        );

        assertThat(response.toString())
                .doesNotContain(rawAccessToken)
                .doesNotContain(rawRefreshToken)
                .contains("accessToken=REDACTED")
                .contains("refreshToken=REDACTED")
                .contains("tokenType=Bearer")
                .contains("expiresIn=900")
                .contains("refreshTokenExpiresAt=" + refreshTokenExpiresAt)
                .contains("sessionExpiresAt=" + sessionExpiresAt);
    }
}
