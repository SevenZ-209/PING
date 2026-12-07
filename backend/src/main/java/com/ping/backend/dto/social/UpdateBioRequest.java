package com.ping.backend.dto.social;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.ping.backend.serialization.StrictJsonRequest;
import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record UpdateBioRequest(
        @JsonProperty(value = "bio", required = true)
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String bio
) implements StrictJsonRequest {
}
