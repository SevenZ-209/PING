package com.ping.backend.service.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record FriendRequestSummary(
        UUID requestId,
        UUID userId,
        String username,
        String displayName,
        Instant createdAt
) {
    public FriendRequestSummary {
        Objects.requireNonNull(requestId, "requestId is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(username, "username is required");
        Objects.requireNonNull(displayName, "displayName is required");
        Objects.requireNonNull(createdAt, "createdAt is required");
    }
}
