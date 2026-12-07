package com.ping.backend.repository;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.entity.UserPair;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface FriendRequestQueries {

    Optional<FriendRequestParticipants> findParticipantsById(UUID requestId);

    Optional<FriendRequest> findPendingByPair(UserPair pair);

    Slice<FriendRequest> findIncomingPending(
            UUID recipientId,
            Pageable pageable
    );

    Slice<FriendRequest> findOutgoingPending(
            UUID requesterId,
            Pageable pageable
    );

    Slice<PendingFriendRequestCandidate> findVisibleIncomingPending(
            UUID actorId,
            Pageable pageable
    );

    Slice<PendingFriendRequestCandidate> findVisibleOutgoingPending(
            UUID actorId,
            Pageable pageable
    );

    Optional<Instant> findLatestDeclinedResolvedAt(
            UUID requesterId,
            UUID recipientId
    );

    List<FriendRequestParticipants> findPendingParticipants(
            UUID viewerId,
            Collection<UUID> candidateIds
    );
}
