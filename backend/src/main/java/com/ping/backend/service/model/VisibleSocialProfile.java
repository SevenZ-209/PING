package com.ping.backend.service.model;

import java.util.OptionalLong;
import java.util.UUID;

public record VisibleSocialProfile(
        UUID userId,
        String username,
        String displayName,
        String bio,
        String avatarObjectKey,
        OptionalLong friendCount
) {
}
