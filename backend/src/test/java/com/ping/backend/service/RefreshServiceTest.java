
package com.ping.backend.service;

import com.ping.backend.dto.auth.AccessToken;
import com.ping.backend.dto.auth.RefreshRequest;
import com.ping.backend.dto.auth.RefreshResponse;
import com.ping.backend.dto.auth.RefreshTokenRotationResult;
import com.ping.backend.exception.InvalidRefreshRequestException;
import com.ping.backend.exception.InvalidRefreshTokenException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RefreshServiceTest {

    private static final String RAW_REFRESH_TOKEN =
            "A".repeat(43);

    @Mock
    private RefreshTokenRotationService refreshTokenRotationService;

    @InjectMocks
    private RefreshService refreshService;

    @Test
    void refresh_whenRotationSucceeds_returnsMappedResponse() {
        String rawAccessToken = "sample-access-token";
        String replacementRefreshToken = "B".repeat(42) + "A";

        Instant refreshTokenExpiresAt =
                Instant.parse("2026-12-01T00:00:00Z");

        Instant sessionExpiresAt =
                Instant.parse("2027-01-30T00:00:00Z");

        RefreshRequest request =
                new RefreshRequest(RAW_REFRESH_TOKEN);

        RefreshTokenRotationResult result =
                new RefreshTokenRotationResult(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        new AccessToken(rawAccessToken, 900L),
                        replacementRefreshToken,
                        refreshTokenExpiresAt,
                        sessionExpiresAt
                );

        when(refreshTokenRotationService.rotate(RAW_REFRESH_TOKEN))
                .thenReturn(result);

        RefreshResponse response = refreshService.refresh(request);

        assertThat(response).isNotNull();

        assertThat(response.accessToken())
                .isEqualTo(rawAccessToken);

        assertThat(response.tokenType())
                .isEqualTo("Bearer");

        assertThat(response.expiresIn())
                .isEqualTo(900L);

        assertThat(response.refreshToken())
                .isEqualTo(replacementRefreshToken);

        assertThat(response.refreshTokenExpiresAt())
                .isEqualTo(refreshTokenExpiresAt);

        assertThat(response.sessionExpiresAt())
                .isEqualTo(sessionExpiresAt);

        verify(refreshTokenRotationService)
                .rotate(RAW_REFRESH_TOKEN);

        verifyNoMoreInteractions(refreshTokenRotationService);
    }

    @Test
    void refresh_whenRequestIsInvalid_propagatesException() {
        String malformedToken = "invalid-token";

        RefreshRequest request =
                new RefreshRequest(malformedToken);

        InvalidRefreshRequestException failure =
                new InvalidRefreshRequestException();

        when(refreshTokenRotationService.rotate(malformedToken))
                .thenThrow(failure);

        assertThatThrownBy(() -> refreshService.refresh(request))
                .isSameAs(failure);

        verify(refreshTokenRotationService)
                .rotate(malformedToken);

        verifyNoMoreInteractions(refreshTokenRotationService);
    }

    @Test
    void refresh_whenTokenIsInvalid_propagatesException() {
        RefreshRequest request =
                new RefreshRequest(RAW_REFRESH_TOKEN);

        InvalidRefreshTokenException failure =
                new InvalidRefreshTokenException();

        when(refreshTokenRotationService.rotate(RAW_REFRESH_TOKEN))
                .thenThrow(failure);

        assertThatThrownBy(() -> refreshService.refresh(request))
                .isSameAs(failure);

        verify(refreshTokenRotationService)
                .rotate(RAW_REFRESH_TOKEN);

        verifyNoMoreInteractions(refreshTokenRotationService);
    }
}
