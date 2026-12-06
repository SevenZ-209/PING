package com.ping.backend.repository;

import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.UserPair;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface FriendshipQueries {

    Optional<Friendship> findActiveByPair(UserPair pair);

    boolean existsActiveByPair(UserPair pair);

    boolean existsCreatedAtOrAfter(UserPair pair, Instant threshold);

    Slice<Friendship> findActiveForUser(
            UUID userId,
            Pageable pageable
    );

    Slice<UUID> findActiveFriendUserIdsWithProfile(
            UUID ownerId,
            Pageable pageable
    );

    Slice<UUID> findVisibleActiveFriendUserIds(
            UUID ownerId,
            UUID viewerId,
            Pageable pageable
    );

    long countVisibleActiveFriendUserIds(
            UUID ownerId,
            UUID viewerId
    );

    long countActiveForUser(UUID userId);

    Set<UUID> findActiveFriendIds(
            UUID viewerId,
            Collection<UUID> candidateIds
    );
}
