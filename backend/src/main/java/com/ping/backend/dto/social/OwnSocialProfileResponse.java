package com.ping.backend.dto.social;

import com.ping.backend.entity.FriendListVisibility;

import java.util.UUID;

public record OwnSocialProfileResponse(
        UUID userId,
        String username,
        String displayName,
        String bio,
        FriendListVisibility friendListVisibility,
        long friendCount
) {
}
