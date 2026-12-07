package com.ping.backend.dto.social;

import com.ping.backend.service.model.FriendRequestSummary;

import java.time.Instant;
import java.util.UUID;

public record FriendRequestSummaryResponse(
        UUID requestId,
        UUID userId,
        String username,
        String displayName,
        Instant createdAt
) {
    public static FriendRequestSummaryResponse from(
            FriendRequestSummary summary
    ) {
        return new FriendRequestSummaryResponse(
                summary.requestId(),
                summary.userId(),
                summary.username(),
                summary.displayName(),
                summary.createdAt()
        );
    }
}
