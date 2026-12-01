package com.ping.backend.repository;

import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.UserPair;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.util.Optional;
import java.util.UUID;

public interface FriendshipQueries {

    Optional<Friendship> findActiveByPair(UserPair pair);

    boolean existsActiveByPair(UserPair pair);

    Slice<Friendship> findActiveForUser(
            UUID userId,
            Pageable pageable
    );

    long countActiveForUser(UUID userId);
}
