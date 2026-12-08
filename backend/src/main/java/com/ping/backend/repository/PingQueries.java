package com.ping.backend.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PingQueries {

    Optional<PingHeader> findScalarHeaderById(UUID pingId);

    Slice<PingFeedCandidate> findAuthorizedActiveFeed(
            UUID viewerId,
            Instant now,
            Pageable pageable
    );

    Optional<PingDetailCandidate> findAuthorizedDetail(
            UUID pingId,
            UUID viewerId,
            Instant now
    );
}
