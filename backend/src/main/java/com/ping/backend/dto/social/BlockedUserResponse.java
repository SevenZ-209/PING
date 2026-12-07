package com.ping.backend.dto.social;

import com.ping.backend.service.model.BlockedUserSummary;

import java.util.UUID;

public record BlockedUserResponse(
        UUID userId,
        String username,
        String displayName
) {
    public static BlockedUserResponse from(BlockedUserSummary summary) {
        return new BlockedUserResponse(
                summary.userId(),
                summary.username(),
                summary.displayName()
        );
    }
}
