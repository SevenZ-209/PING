package com.ping.backend.repository;

import java.util.UUID;

public record PingParticipationSummary(
        UUID pingId,
        long authoritativeOccupiedFriendSeats,
        long visibleJoinerCount,
        boolean joinedByViewer
) {
}
