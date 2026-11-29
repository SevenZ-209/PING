package com.ping.backend.dto.auth;

public record LoginRequest(
        String email,
        String password
) {

    @Override
    public String toString() {
        return "LoginRequest[password=REDACTED]";
    }
}
