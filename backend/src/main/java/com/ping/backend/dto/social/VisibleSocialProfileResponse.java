package com.ping.backend.dto.social;

import java.util.UUID;

public record VisibleSocialProfileResponse(
        UUID userId,
        String username,
        String displayName,
        String bio,
        Long friendCount
) {
}
