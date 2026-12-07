package com.ping.backend.dto.social;

import com.ping.backend.service.model.FriendSummary;

import java.util.UUID;

public record FriendSummaryResponse(
        UUID userId,
        String username,
        String displayName
) {
    public static FriendSummaryResponse from(FriendSummary summary) {
        return new FriendSummaryResponse(
                summary.userId(),
                summary.username(),
                summary.displayName()
        );
    }
}
