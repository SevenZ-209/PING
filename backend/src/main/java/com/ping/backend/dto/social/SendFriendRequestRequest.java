package com.ping.backend.dto.social;

import com.ping.backend.serialization.StrictJsonRequest;
import com.ping.backend.serialization.StrictUuidDeserializer;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.UUID;

public record SendFriendRequestRequest(
        @JsonDeserialize(using = StrictUuidDeserializer.class)
        @NotNull UUID recipientId
) implements StrictJsonRequest {
}
