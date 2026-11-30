package com.ping.backend.dto.auth;

import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record LoginRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String email,
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String password
) {

    @Override
    public String toString() {
        return "LoginRequest[password=REDACTED]";
    }
}
