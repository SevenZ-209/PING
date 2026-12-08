package com.ping.backend.repository;

import com.ping.backend.entity.PingParticipantStatus;

import java.util.UUID;

public record PingParticipantState(
        UUID participantId,
        UUID friendshipId,
        PingParticipantStatus status
) {
}
