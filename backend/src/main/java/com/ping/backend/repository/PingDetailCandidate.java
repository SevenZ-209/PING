package com.ping.backend.repository;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingStatus;

import java.time.Instant;
import java.util.UUID;

public record PingDetailCandidate(
        UUID pingId,
        UUID creatorId,
        String title,
        PingCategory category,
        String locationText,
        String note,
        PingAudienceType audienceType,
        Instant startsAt,
        Instant expiresAt,
        Integer maxParticipants,
        PingStatus status,
        Instant cancelledAt,
        Instant createdAt,
        Instant updatedAt
) {
}
