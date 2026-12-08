package com.ping.backend.service.model;

import com.ping.backend.entity.PingAudienceType;

import java.util.Objects;
import java.util.UUID;

public record PingAudienceAuthorization(
        UUID pingId,
        UUID creatorId,
        PingAudienceType audienceType,
        UUID candidateFriendshipId,
        boolean creator
) {

    public PingAudienceAuthorization {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(audienceType, "audienceType is required");
        if (creator && candidateFriendshipId != null) {
            throw new IllegalArgumentException(
                    "Creator authorization must not carry a candidateFriendshipId"
            );
        }
        if (!creator && candidateFriendshipId == null) {
            throw new IllegalArgumentException(
                    "Non-creator authorization requires candidateFriendshipId"
            );
        }
    }

    public static PingAudienceAuthorization creator(
            UUID pingId,
            UUID creatorId,
            PingAudienceType audienceType
    ) {
        return new PingAudienceAuthorization(
                pingId,
                creatorId,
                audienceType,
                null,
                true
        );
    }

    public static PingAudienceAuthorization friend(
            UUID pingId,
            UUID creatorId,
            PingAudienceType audienceType,
            UUID candidateFriendshipId
    ) {
        return new PingAudienceAuthorization(
                pingId,
                creatorId,
                audienceType,
                candidateFriendshipId,
                false
        );
    }
}
