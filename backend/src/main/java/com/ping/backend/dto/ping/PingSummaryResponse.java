package com.ping.backend.dto.ping;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingEffectiveStatus;
import com.ping.backend.service.model.PingFeedItem;

import java.time.Instant;
import java.util.UUID;

public record PingSummaryResponse(
        UUID pingId,
        PingUserSummaryResponse creator,
        String title,
        PingCategory category,
        String locationText,
        PingAudienceType audienceType,
        Instant startsAt,
        Instant expiresAt,
        Instant createdAt,
        PingEffectiveStatus effectiveStatus,
        long visibleParticipantCount,
        Integer maxParticipants,
        boolean joinedByViewer,
        boolean canJoin
) {
    public static PingSummaryResponse from(PingFeedItem item) {
        return new PingSummaryResponse(
                item.pingId(),
                PingUserSummaryResponse.from(item.creator()),
                item.title(),
                item.category(),
                item.locationText(),
                item.audienceType(),
                item.startsAt(),
                item.expiresAt(),
                item.createdAt(),
                PingEffectiveStatus.ACTIVE,
                item.visibleParticipantCount(),
                item.maxParticipants(),
                item.joinedByViewer(),
                item.canJoin()
        );
    }
}
