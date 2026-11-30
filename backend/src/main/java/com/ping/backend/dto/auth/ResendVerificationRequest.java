package com.ping.backend.dto.auth;

import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record ResendVerificationRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String email
) {}
