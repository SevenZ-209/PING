package com.ping.backend.repository.impl;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.entity.FriendRequestStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.repository.FriendRequestParticipants;
import com.ping.backend.repository.FriendRequestQueries;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class FriendRequestQueriesImpl implements FriendRequestQueries {

    private final EntityManager entityManager;

    public FriendRequestQueriesImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public Optional<FriendRequestParticipants> findParticipantsById(
            UUID requestId
    ) {
        Objects.requireNonNull(requestId, "requestId is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<FriendRequestParticipants> query =
                cb.createQuery(FriendRequestParticipants.class);
        Root<FriendRequest> request = query.from(FriendRequest.class);

        query.select(cb.construct(
                        FriendRequestParticipants.class,
                        request.<UUID>get("requesterId"),
                        request.<UUID>get("recipientId")
                ))
                .where(cb.equal(request.get("id"), requestId));

        return Optional.ofNullable(
                entityManager.createQuery(query).getSingleResultOrNull()
        );
    }

    @Override
    public Optional<FriendRequest> findPendingByPair(UserPair pair) {
        Objects.requireNonNull(pair, "pair is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<FriendRequest> query =
                cb.createQuery(FriendRequest.class);
        Root<FriendRequest> request = query.from(FriendRequest.class);

        Predicate forward = cb.and(
                cb.equal(request.get("requesterId"), pair.lowId()),
                cb.equal(request.get("recipientId"), pair.highId())
        );
        Predicate reverse = cb.and(
                cb.equal(request.get("requesterId"), pair.highId()),
                cb.equal(request.get("recipientId"), pair.lowId())
        );

        query.select(request)
                .where(cb.and(
                        cb.equal(
                                request.get("status"),
                                FriendRequestStatus.PENDING
                        ),
                        cb.or(forward, reverse)
                ));

        return Optional.ofNullable(
                entityManager.createQuery(query).getSingleResultOrNull()
        );
    }

    @Override
    public Slice<FriendRequest> findIncomingPending(
            UUID recipientId,
            Pageable pageable
    ) {
        Objects.requireNonNull(recipientId, "recipientId is required");
        return findPendingByParticipant("recipientId", recipientId, pageable);
    }

    @Override
    public Slice<FriendRequest> findOutgoingPending(
            UUID requesterId,
            Pageable pageable
    ) {
        Objects.requireNonNull(requesterId, "requesterId is required");
        return findPendingByParticipant("requesterId", requesterId, pageable);
    }

    @Override
    public Optional<Instant> findLatestDeclinedResolvedAt(
            UUID requesterId,
            UUID recipientId
    ) {
        Objects.requireNonNull(requesterId, "requesterId is required");
        Objects.requireNonNull(recipientId, "recipientId is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Instant> query = cb.createQuery(Instant.class);
        Root<FriendRequest> request = query.from(FriendRequest.class);

        query.select(request.<Instant>get("resolvedAt"))
                .where(cb.and(
                        cb.equal(request.get("requesterId"), requesterId),
                        cb.equal(request.get("recipientId"), recipientId),
                        cb.equal(
                                request.get("status"),
                                FriendRequestStatus.DECLINED
                        )
                ))
                .orderBy(
                        cb.desc(request.get("resolvedAt")),
                        cb.asc(request.get("id"))
                );

        return Optional.ofNullable(
                entityManager.createQuery(query)
                        .setMaxResults(1)
                        .getSingleResultOrNull()
        );
    }

    @Override
    public List<FriendRequestParticipants> findPendingParticipants(
            UUID viewerId,
            Collection<UUID> candidateIds
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Set<UUID> candidates = discoveryCandidates(candidateIds);
        if (candidates.isEmpty()) {
            return List.of();
        }

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<FriendRequestParticipants> query =
                cb.createQuery(FriendRequestParticipants.class);
        Root<FriendRequest> request = query.from(FriendRequest.class);

        Predicate outgoing = cb.and(
                cb.equal(request.get("requesterId"), viewerId),
                request.get("recipientId").in(candidates)
        );
        Predicate incoming = cb.and(
                cb.equal(request.get("recipientId"), viewerId),
                request.get("requesterId").in(candidates)
        );
        query.select(cb.construct(
                        FriendRequestParticipants.class,
                        request.<UUID>get("requesterId"),
                        request.<UUID>get("recipientId")
                ))
                .where(cb.and(
                        cb.equal(
                                request.get("status"),
                                FriendRequestStatus.PENDING
                        ),
                        cb.or(outgoing, incoming)
                ));

        return entityManager.createQuery(query).getResultList();
    }

    private Slice<FriendRequest> findPendingByParticipant(
            String participantField,
            UUID participantId,
            Pageable pageable
    ) {
        PageWindow pageWindow = validatePageable(pageable);

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<FriendRequest> query =
                cb.createQuery(FriendRequest.class);
        Root<FriendRequest> request = query.from(FriendRequest.class);

        query.select(request)
                .where(cb.and(
                        cb.equal(request.get(participantField), participantId),
                        cb.equal(
                                request.get("status"),
                                FriendRequestStatus.PENDING
                        )
                ))
                .orderBy(
                        cb.desc(request.get("createdAt")),
                        cb.asc(request.get("id"))
                );

        TypedQuery<FriendRequest> typedQuery = entityManager.createQuery(query)
                .setFirstResult(pageWindow.offset())
                .setMaxResults(pageWindow.fetchSize());
        List<FriendRequest> rows = typedQuery.getResultList();
        boolean hasNext = rows.size() > pageable.getPageSize();
        List<FriendRequest> content = hasNext
                ? List.copyOf(rows.subList(0, pageable.getPageSize()))
                : rows;

        return new SliceImpl<>(content, pageable, hasNext);
    }

    private PageWindow validatePageable(Pageable pageable) {
        Objects.requireNonNull(pageable, "pageable is required");

        if (pageable.isUnpaged()) {
            throw new IllegalArgumentException("pageable must be paged");
        }
        if (pageable.getSort().isSorted()) {
            throw new IllegalArgumentException(
                    "pageable sort is not supported"
            );
        }

        long offset = pageable.getOffset();
        if (offset < 0) {
            throw new IllegalArgumentException(
                    "pageable offset must not be negative"
            );
        }
        if (offset > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "pageable offset exceeds the JPA limit"
            );
        }

        int pageSize = pageable.getPageSize();
        if (pageSize <= 0) {
            throw new IllegalArgumentException(
                    "pageable size must be positive"
            );
        }
        if (pageSize == Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "pageable size exceeds the JPA fetch limit"
            );
        }

        return new PageWindow(
                Math.toIntExact(offset),
                Math.addExact(pageSize, 1)
        );
    }

    private Set<UUID> discoveryCandidates(
            Collection<UUID> candidateIds
    ) {
        Objects.requireNonNull(candidateIds, "candidateIds is required");
        if (candidateIds.size() > 50) {
            throw new IllegalArgumentException(
                    "candidateIds must contain at most 50 values"
            );
        }
        LinkedHashSet<UUID> candidates = new LinkedHashSet<>();
        for (UUID candidateId : candidateIds) {
            candidates.add(Objects.requireNonNull(
                    candidateId,
                    "candidateId is required"
            ));
        }
        return candidates;
    }

    private record PageWindow(int offset, int fetchSize) {
    }
}
