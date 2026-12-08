package com.ping.backend.service.model;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public record CreatePingCommand(
        String title,
        PingCategory category,
        String locationText,
        String note,
        PingAudienceType audienceType,
        List<UUID> recipientIds,
        Instant startsAt,
        Integer durationMinutes,
        Integer maxParticipants
) {

    public CreatePingCommand {
        recipientIds = recipientIds == null
                ? null
                : Collections.unmodifiableList(new ArrayList<>(recipientIds));
    }
}
