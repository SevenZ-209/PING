package com.ping.backend.dto;

import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import jakarta.validation.constraints.NotBlank;

public record VerifyEmailRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        @NotBlank String token
) {

    @Override
    public String toString() {
        return "VerifyEmailRequest[token=REDACTED]";
    }
}
