package com.ping.backend.service.model;

import java.util.UUID;

public record FriendSummary(
        UUID userId,
        String username,
        String displayName,
        String avatarObjectKey
) {
}
