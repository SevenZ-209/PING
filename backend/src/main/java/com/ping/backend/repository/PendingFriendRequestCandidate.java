package com.ping.backend.repository;

import java.time.Instant;
import java.util.UUID;

public record PendingFriendRequestCandidate(
        UUID requestId,
        UUID counterpartId,
        Instant createdAt
) {
}
