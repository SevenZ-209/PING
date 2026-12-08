package com.ping.backend.dto.ping;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.serialization.StrictInstantDeserializer;
import com.ping.backend.serialization.StrictIntegerDeserializer;
import com.ping.backend.serialization.StrictJsonRequest;
import com.ping.backend.serialization.StrictPingAudienceTypeDeserializer;
import com.ping.backend.serialization.StrictPingCategoryDeserializer;
import com.ping.backend.serialization.StrictStringDeserializer;
import com.ping.backend.serialization.StrictUuidDeserializer;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record CreatePingRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String title,

        @JsonDeserialize(using = StrictPingCategoryDeserializer.class)
        PingCategory category,

        @JsonDeserialize(using = StrictStringDeserializer.class)
        String locationText,

        @JsonDeserialize(using = StrictStringDeserializer.class)
        String note,

        @NotNull
        @JsonDeserialize(using = StrictPingAudienceTypeDeserializer.class)
        PingAudienceType audienceType,

        @JsonDeserialize(contentUsing = StrictUuidDeserializer.class)
        List<UUID> recipientIds,

        @JsonDeserialize(using = StrictInstantDeserializer.class)
        Instant startsAt,

        @JsonDeserialize(using = StrictIntegerDeserializer.class)
        Integer durationMinutes,

        @JsonDeserialize(using = StrictIntegerDeserializer.class)
        Integer maxParticipants
) implements StrictJsonRequest {
}
