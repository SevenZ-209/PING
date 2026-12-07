package com.ping.backend.serialization;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import tools.jackson.databind.JsonNode;

public interface StrictJsonRequest {

    @JsonAnySetter
    default void rejectUnknownProperty(String name, JsonNode value) {
        throw new IllegalArgumentException("Unknown JSON property");
    }
}
