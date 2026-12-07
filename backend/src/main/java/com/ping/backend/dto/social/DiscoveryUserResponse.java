package com.ping.backend.dto.social;

import com.ping.backend.service.model.DiscoveryResult;
import com.ping.backend.service.model.RelationshipContext;

import java.util.UUID;

public record DiscoveryUserResponse(
        UUID userId,
        String username,
        String displayName,
        RelationshipContext relationshipContext
) {
    public static DiscoveryUserResponse from(DiscoveryResult result) {
        return new DiscoveryUserResponse(
                result.userId(),
                result.username(),
                result.displayName(),
                result.relationshipContext()
        );
    }
}