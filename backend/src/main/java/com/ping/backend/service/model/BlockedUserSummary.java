package com.ping.backend.service.model;

import java.util.UUID;

public record BlockedUserSummary(
        UUID userId,
        String username,
        String displayName,
        String avatarObjectKey
) {
}
