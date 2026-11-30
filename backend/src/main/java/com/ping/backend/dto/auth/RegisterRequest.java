package com.ping.backend.dto.auth;

import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record RegisterRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String email,
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String password,
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String displayName
) {

    @Override
    public String toString() {
        return "RegisterRequest[password=REDACTED]";
    }
}
