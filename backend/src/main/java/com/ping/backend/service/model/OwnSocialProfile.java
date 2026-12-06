package com.ping.backend.service.model;

import com.ping.backend.entity.FriendListVisibility;

import java.util.UUID;

public record OwnSocialProfile(
        UUID userId,
        String username,
        String displayName,
        String bio,
        String avatarObjectKey,
        FriendListVisibility friendListVisibility,
        long friendCount
) {
}
