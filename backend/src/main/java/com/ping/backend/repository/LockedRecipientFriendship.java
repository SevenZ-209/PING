package com.ping.backend.repository;

import java.util.UUID;

public record LockedRecipientFriendship(
        UUID partnerId,
        UUID friendshipId
) {
}
