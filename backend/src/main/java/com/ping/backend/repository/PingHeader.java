package com.ping.backend.repository;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingStatus;

import java.time.Instant;
import java.util.UUID;

public record PingHeader(
        UUID pingId,
        UUID creatorId,
        PingAudienceType audienceType,
        PingStatus status,
        Instant expiresAt,
        Integer maxParticipants
) {
}
