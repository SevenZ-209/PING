package com.ping.backend.service.model;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;

import java.time.Instant;
import java.util.UUID;

public record PingFeedItem(
        UUID pingId,
        PingUserSummary creator,
        String title,
        PingCategory category,
        String locationText,
        PingAudienceType audienceType,
        Instant startsAt,
        Instant expiresAt,
        Instant createdAt,
        Integer maxParticipants,
        long visibleParticipantCount,
        boolean joinedByViewer,
        boolean canJoin
) {
}
