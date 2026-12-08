package com.ping.backend.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PingParticipantQueries {

    Optional<PingParticipantState> findRawParticipationState(
            UUID pingId,
            UUID userId
    );

    boolean existsValidJoinedParticipation(UUID pingId, UUID userId);

    boolean existsValidParticipationForProtectiveLeave(
            UUID pingId,
            UUID userId
    );

    long countAuthoritativeOccupiedFriendSeats(UUID pingId);

    long countVisibleJoiners(UUID pingId, UUID viewerId);

    Slice<UUID> findVisibleJoinerUserIds(
            UUID pingId,
            UUID viewerId,
            Pageable pageable
    );

    List<PingParticipationSummary> findParticipationSummaries(
            Collection<UUID> pingIds,
            UUID viewerId
    );
}
