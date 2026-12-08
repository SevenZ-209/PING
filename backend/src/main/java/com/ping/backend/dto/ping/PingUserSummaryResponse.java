package com.ping.backend.dto.ping;

import com.ping.backend.service.model.PingUserSummary;

import java.util.UUID;

public record PingUserSummaryResponse(
        UUID userId,
        String username,
        String displayName
) {
    public static PingUserSummaryResponse from(PingUserSummary summary) {
        return new PingUserSummaryResponse(
                summary.userId(),
                summary.username(),
                summary.displayName()
        );
    }
}
