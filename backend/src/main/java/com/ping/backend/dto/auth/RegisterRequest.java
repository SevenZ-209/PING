package com.ping.backend.dto.auth;

public record RegisterRequest(
        String email,
        String password,
        String displayName
) {

    @Override
    public String toString() {
        return "RegisterRequest[password=REDACTED]";
    }
}
