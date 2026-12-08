package com.ping.backend.dto.ping;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingEffectiveStatus;
import com.ping.backend.service.model.PingDetail;

import java.time.Instant;
import java.util.UUID;

public record PingDetailResponse(
        UUID pingId,
        PingUserSummaryResponse creator,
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
        long visibleParticipantCount,
        Integer maxParticipants,
        boolean joinedByViewer,
        boolean canJoin
) {
    public static PingDetailResponse from(PingDetail detail) {
        return new PingDetailResponse(
                detail.pingId(),
                PingUserSummaryResponse.from(detail.creator()),
                detail.title(),
                detail.category(),
                detail.locationText(),
                detail.note(),
                detail.audienceType(),
                detail.effectiveStatus(),
                detail.startsAt(),
                detail.expiresAt(),
                detail.cancelledAt(),
                detail.createdAt(),
                detail.updatedAt(),
                detail.visibleParticipantCount(),
                detail.maxParticipants(),
                detail.joinedByViewer(),
                detail.canJoin()
        );
    }
}
