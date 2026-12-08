package com.ping.backend.repository;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;

import java.time.Instant;
import java.util.UUID;

public record PingFeedCandidate(
        UUID pingId,
        UUID creatorId,
        String title,
        PingCategory category,
        String locationText,
        PingAudienceType audienceType,
        Instant startsAt,
        Instant expiresAt,
        Instant createdAt,
        Integer maxParticipants
) {
}
