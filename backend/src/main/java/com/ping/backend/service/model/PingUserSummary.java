package com.ping.backend.service.model;

import java.util.UUID;

public record PingUserSummary(
        UUID userId,
        String username,
        String displayName
) {
}
