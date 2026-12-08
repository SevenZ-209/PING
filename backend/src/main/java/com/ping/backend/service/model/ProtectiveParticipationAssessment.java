package com.ping.backend.service.model;

import java.util.Objects;
import java.util.UUID;

public record ProtectiveParticipationAssessment(
        ProtectiveParticipationStatus status,
        UUID participantId,
        UUID pinnedFriendshipId
) {

    public ProtectiveParticipationAssessment {
        Objects.requireNonNull(status, "status is required");
        if (status == ProtectiveParticipationStatus.MISSING) {
            if (participantId != null || pinnedFriendshipId != null) {
                throw new IllegalArgumentException(
                        "Missing participation must not carry IDs"
                );
            }
        } else {
            Objects.requireNonNull(
                    participantId,
                    "participantId is required when participation exists"
            );
            Objects.requireNonNull(
                    pinnedFriendshipId,
                    "pinnedFriendshipId is required when participation exists"
            );
        }
    }

    public boolean isValidForProtectiveLeave() {
        return status == ProtectiveParticipationStatus.VALID_JOINED
                || status == ProtectiveParticipationStatus.VALID_LEFT;
    }
}
