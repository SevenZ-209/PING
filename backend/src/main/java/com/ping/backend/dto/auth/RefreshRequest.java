
package com.ping.backend.dto.auth;

public record RefreshRequest(
        String refreshToken
) {

    @Override
    public String toString() {
        return "RefreshRequest[refreshToken=REDACTED]";
    }
}
