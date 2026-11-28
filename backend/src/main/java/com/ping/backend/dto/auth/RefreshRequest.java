
package com.ping.backend.dto.auth;

import com.ping.backend.serialization.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record RefreshRequest(
        @JsonDeserialize(using = StrictStringDeserializer.class)
        String refreshToken
) {

    @Override
    public String toString() {
        return "RefreshRequest[refreshToken=REDACTED]";
    }
}
