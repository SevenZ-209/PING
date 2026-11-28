
package com.ping.backend.dto.auth;

import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record LogoutRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String refreshToken
) {

    @Override
    public String toString() {
        return "LogoutRequest[refreshToken=REDACTED]";
    }
}
