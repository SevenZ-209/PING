package com.ping.backend.repository.impl;

import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.UserPair;
import com.ping.backend.repository.FriendshipQueries;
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
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class FriendshipQueriesImpl implements FriendshipQueries {

    private final EntityManager entityManager;

    public FriendshipQueriesImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public Optional<Friendship> findActiveByPair(UserPair pair) {
        Objects.requireNonNull(pair, "pair is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Friendship> query =
                cb.createQuery(Friendship.class);
        Root<Friendship> friendship = query.from(Friendship.class);

        query.select(friendship)
                .where(activePairPredicate(cb, friendship, pair));

        return Optional.ofNullable(
                entityManager.createQuery(query).getSingleResultOrNull()
        );
    }

    @Override
    public boolean existsActiveByPair(UserPair pair) {
        Objects.requireNonNull(pair, "pair is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Integer> query = cb.createQuery(Integer.class);
        Root<Friendship> friendship = query.from(Friendship.class);

        query.select(cb.literal(1))
                .where(activePairPredicate(cb, friendship, pair));

        return entityManager.createQuery(query)
                .setMaxResults(1)
                .getSingleResultOrNull() != null;
    }

    @Override
    public boolean existsCreatedAtOrAfter(
            UserPair pair,
            Instant threshold
    ) {
        Objects.requireNonNull(pair, "pair is required");
        Objects.requireNonNull(threshold, "threshold is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Integer> query = cb.createQuery(Integer.class);
        Root<Friendship> friendship = query.from(Friendship.class);

        query.select(cb.literal(1))
                .where(cb.and(
                        pairPredicate(cb, friendship, pair),
                        cb.greaterThanOrEqualTo(
                                friendship.get("createdAt"),
                                threshold
                        )
                ));

        return entityManager.createQuery(query)
                .setMaxResults(1)
                .getSingleResultOrNull() != null;
    }

    @Override
    public Slice<Friendship> findActiveForUser(
            UUID userId,
            Pageable pageable
    ) {
        Objects.requireNonNull(userId, "userId is required");
        PageWindow pageWindow = validatePageable(pageable);

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Friendship> query =
                cb.createQuery(Friendship.class);
        Root<Friendship> friendship = query.from(Friendship.class);

        query.select(friendship)
                .where(activeUserPredicate(cb, friendship, userId))
                .orderBy(
                        cb.desc(friendship.get("createdAt")),
                        cb.asc(friendship.get("id"))
                );

        TypedQuery<Friendship> typedQuery = entityManager.createQuery(query)
                .setFirstResult(pageWindow.offset())
                .setMaxResults(pageWindow.fetchSize());
        List<Friendship> rows = typedQuery.getResultList();
        boolean hasNext = rows.size() > pageable.getPageSize();
        List<Friendship> content = hasNext
                ? List.copyOf(rows.subList(0, pageable.getPageSize()))
                : rows;

        return new SliceImpl<>(content, pageable, hasNext);
    }

    @Override
    public long countActiveForUser(UUID userId) {
        Objects.requireNonNull(userId, "userId is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Long> query = cb.createQuery(Long.class);
        Root<Friendship> friendship = query.from(Friendship.class);

        query.select(cb.count(friendship))
                .where(activeUserPredicate(cb, friendship, userId));

        return entityManager.createQuery(query).getSingleResult();
    }

    private Predicate activePairPredicate(
            CriteriaBuilder cb,
            Root<Friendship> friendship,
            UserPair pair
    ) {
        return cb.and(
                pairPredicate(cb, friendship, pair),
                cb.isNull(friendship.get("endedAt"))
        );
    }

    private Predicate pairPredicate(
            CriteriaBuilder cb,
            Root<Friendship> friendship,
            UserPair pair
    ) {
        return cb.and(
                cb.equal(friendship.get("userLowId"), pair.lowId()),
                cb.equal(friendship.get("userHighId"), pair.highId())
        );
    }

    private Predicate activeUserPredicate(
            CriteriaBuilder cb,
            Root<Friendship> friendship,
            UUID userId
    ) {
        return cb.and(
                cb.isNull(friendship.get("endedAt")),
                cb.or(
                        cb.equal(friendship.get("userLowId"), userId),
                        cb.equal(friendship.get("userHighId"), userId)
                )
        );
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

    private record PageWindow(int offset, int fetchSize) {
    }
}
