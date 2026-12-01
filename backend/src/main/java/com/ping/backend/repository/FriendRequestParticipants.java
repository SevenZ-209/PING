package com.ping.backend.repository;

import java.util.UUID;

public record FriendRequestParticipants(
        UUID requesterId,
        UUID recipientId
) {
}
