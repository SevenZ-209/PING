package com.ping.backend.service.model;

import org.springframework.data.domain.Slice;

import java.util.UUID;

public record PingParticipantsPage(
        UUID pingId,
        PingUserSummary creator,
        long visibleParticipantCount,
        Slice<PingUserSummary> participants
) {
}
