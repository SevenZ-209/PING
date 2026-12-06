package com.ping.backend.service.model;

import java.util.Objects;
import java.util.UUID;

public record DiscoveryResult(
        UUID userId,
        String username,
        String displayName,
        String avatarObjectKey,
        RelationshipContext relationshipContext
) {
    public DiscoveryResult {
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(username, "username is required");
        Objects.requireNonNull(displayName, "displayName is required");
        Objects.requireNonNull(
                relationshipContext,
                "relationshipContext is required"
        );
    }
}
