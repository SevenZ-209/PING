package com.ping.backend.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.util.UUID;

public interface UserBlockQueries {

    boolean existsEitherDirection(UUID firstId, UUID secondId);

    Slice<UUID> findBlockedUserIds(
            UUID blockerId,
            Pageable pageable
    );
}
