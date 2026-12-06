package com.ping.backend.repository;

import com.ping.backend.service.model.DiscoveryCandidate;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;

import java.util.UUID;

public interface UserDiscoveryQueries {

    Slice<DiscoveryCandidate> searchCandidates(
            UUID viewerId,
            UserSearchCriteria criteria,
            Pageable pageable
    );
}
