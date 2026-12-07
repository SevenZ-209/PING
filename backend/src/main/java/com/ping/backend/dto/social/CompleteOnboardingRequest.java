package com.ping.backend.dto.social;

import com.ping.backend.serialization.StrictJsonRequest;
import com.ping.backend.serialization.StrictStringDeserializer;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

public record CompleteOnboardingRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        @NotNull String username
) implements StrictJsonRequest {
}
