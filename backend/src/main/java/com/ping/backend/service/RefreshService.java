
package com.ping.backend.service;

import com.ping.backend.dto.auth.RefreshRequest;
import com.ping.backend.dto.auth.RefreshResponse;
import com.ping.backend.dto.auth.RefreshTokenRotationResult;
import org.springframework.stereotype.Service;

@Service
public class RefreshService {

    private final RefreshTokenRotationService refreshTokenRotationService;

    public RefreshService(
            RefreshTokenRotationService refreshTokenRotationService
    ) {
        this.refreshTokenRotationService = refreshTokenRotationService;
    }

    public RefreshResponse refresh(RefreshRequest request) {
        RefreshTokenRotationResult result =
                refreshTokenRotationService.rotate(request.refreshToken());

        return new RefreshResponse(
                result.accessToken().token(),
                "Bearer",
                result.accessToken().expiresIn(),
                result.rawRefreshToken(),
                result.refreshTokenExpiresAt(),
                result.sessionExpiresAt()
        );
    }
}
