package com.ping.backend.service.model;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingEffectiveStatus;

import java.time.Instant;
import java.util.UUID;

public record PingDetail(
        UUID pingId,
        PingUserSummary creator,
        String title,
        PingCategory category,
        String locationText,
        String note,
        PingAudienceType audienceType,
        PingEffectiveStatus effectiveStatus,
        Instant startsAt,
        Instant expiresAt,
        Instant cancelledAt,
        Instant createdAt,
        Instant updatedAt,
        Integer maxParticipants,
        long visibleParticipantCount,
        boolean joinedByViewer,
        boolean canJoin
) {
}
