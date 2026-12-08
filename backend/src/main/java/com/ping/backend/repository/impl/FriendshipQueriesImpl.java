package com.ping.backend.repository.impl;

import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.UserPair;
import com.ping.backend.entity.UserBlock;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.repository.FriendshipQueries;
import com.ping.backend.repository.LockedRecipientFriendship;
import com.ping.backend.validation.PublicPaginationValidator;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class FriendshipQueriesImpl implements FriendshipQueries {

    private static final String LOCK_EXACT_GENERATION_FOR_SHARE_SQL = """
            SELECT id
            FROM friendships
            WHERE id = ?
              AND user_low_id = ?
              AND user_high_id = ?
              AND ended_at IS NULL
            FOR SHARE
            """;

    private static final String LOCK_BATCH_GENERATIONS_FOR_SHARE_SQL = """
            SELECT id, user_low_id, user_high_id
            FROM friendships
            WHERE id = ANY (?)
              AND ended_at IS NULL
              AND (user_low_id = ? OR user_high_id = ?)
            ORDER BY user_low_id ASC, user_high_id ASC
            FOR SHARE
            """;

    private final EntityManager entityManager;
    private final PostgresPingLockSupport pingLockSupport;

    public FriendshipQueriesImpl(EntityManager entityManager) {
        this(entityManager, new PostgresPingLockSupport(entityManager));
    }

    @Autowired
    public FriendshipQueriesImpl(
            EntityManager entityManager,
            PostgresPingLockSupport pingLockSupport
    ) {
        this.entityManager = entityManager;
        this.pingLockSupport = pingLockSupport;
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
    public Optional<UUID> findActiveFriendshipIdByPair(UserPair pair) {
        Objects.requireNonNull(pair, "pair is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<UUID> query = cb.createQuery(UUID.class);
        Root<Friendship> friendship = query.from(Friendship.class);

        query.select(friendship.<UUID>get("id"))
                .where(activePairPredicate(cb, friendship, pair));

        return Optional.ofNullable(
                entityManager.createQuery(query).getSingleResultOrNull()
        );
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<UUID> lockActiveOwnedFriendshipIdForShare(
            UUID candidateFriendshipId,
            UserPair pair
    ) {
        Objects.requireNonNull(
                candidateFriendshipId,
                "candidateFriendshipId is required"
        );
        Objects.requireNonNull(pair, "pair is required");

        return pingLockSupport.executeWithLockTimeout(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    LOCK_EXACT_GENERATION_FOR_SHARE_SQL
            )) {
                statement.setObject(1, candidateFriendshipId);
                statement.setObject(2, pair.lowId());
                statement.setObject(3, pair.highId());
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        return Optional.of(resultSet.getObject("id", UUID.class));
                    }
                    return Optional.empty();
                }
            }
        });
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<LockedRecipientFriendship> lockActiveFriendshipsForShareOrdered(
            UUID actorId,
            Collection<UUID> candidateFriendshipIds
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(
                candidateFriendshipIds,
                "candidateFriendshipIds is required"
        );
        if (candidateFriendshipIds.size() > PublicPaginationValidator.MAXIMUM_SIZE) {
            throw new IllegalArgumentException(
                    "candidateFriendshipIds must contain at most "
                            + PublicPaginationValidator.MAXIMUM_SIZE
                            + " values"
            );
        }
        if (candidateFriendshipIds.isEmpty()) {
            return List.of();
        }

        LinkedHashSet<UUID> uniqueIds = new LinkedHashSet<>();
        for (UUID candidateId : candidateFriendshipIds) {
            uniqueIds.add(Objects.requireNonNull(
                    candidateId,
                    "candidateFriendshipId is required"
            ));
        }

        return pingLockSupport.executeWithLockTimeout(connection -> {
            Array uuidArray = connection.createArrayOf(
                    "uuid",
                    uniqueIds.toArray(new UUID[0])
            );
            try (PreparedStatement statement = connection.prepareStatement(
                    LOCK_BATCH_GENERATIONS_FOR_SHARE_SQL
            )) {
                statement.setArray(1, uuidArray);
                statement.setObject(2, actorId);
                statement.setObject(3, actorId);

                try (ResultSet resultSet = statement.executeQuery()) {
                    List<LockedRecipientFriendship> locked = new ArrayList<>();
                    while (resultSet.next()) {
                        UUID friendshipId = resultSet.getObject("id", UUID.class);
                        UUID lowId = resultSet.getObject("user_low_id", UUID.class);
                        UUID highId = resultSet.getObject("user_high_id", UUID.class);
                        UUID partnerId = actorId.equals(lowId) ? highId : lowId;
                        locked.add(new LockedRecipientFriendship(
                                partnerId,
                                friendshipId
                        ));
                    }
                    return List.copyOf(locked);
                }
            } finally {
                uuidArray.free();
            }
        });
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
    public Slice<UUID> findActiveFriendUserIdsWithProfile(
            UUID ownerId,
            Pageable pageable
    ) {
        Objects.requireNonNull(ownerId, "ownerId is required");
        PageWindow pageWindow = validatePageable(pageable);

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<UUID> query = cb.createQuery(UUID.class);
        Root<Friendship> friendship = query.from(Friendship.class);
        Root<UserProfile> profile = query.from(UserProfile.class);
        Expression<UUID> friendUserId = cb.<UUID>selectCase()
                .when(
                        cb.equal(friendship.get("userLowId"), ownerId),
                        friendship.<UUID>get("userHighId")
                )
                .otherwise(friendship.<UUID>get("userLowId"));

        query.select(friendUserId)
                .where(cb.and(
                        activeUserPredicate(cb, friendship, ownerId),
                        cb.equal(profile.get("userId"), friendUserId)
                ))
                .orderBy(
                        cb.desc(friendship.get("createdAt")),
                        cb.asc(friendship.get("id"))
                );

        TypedQuery<UUID> typedQuery = entityManager.createQuery(query)
                .setFirstResult(pageWindow.offset())
                .setMaxResults(pageWindow.fetchSize());
        List<UUID> rows = typedQuery.getResultList();
        boolean hasNext = rows.size() > pageable.getPageSize();
        List<UUID> content = hasNext
                ? List.copyOf(rows.subList(0, pageable.getPageSize()))
                : rows;

        return new SliceImpl<>(content, pageable, hasNext);
    }

    @Override
    public Slice<UUID> findVisibleActiveFriendUserIds(
            UUID ownerId,
            UUID viewerId,
            Pageable pageable
    ) {
        Objects.requireNonNull(ownerId, "ownerId is required");
        Objects.requireNonNull(viewerId, "viewerId is required");
        PageWindow pageWindow = validatePageable(pageable);

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<UUID> query = cb.createQuery(UUID.class);
        Root<Friendship> friendship = query.from(Friendship.class);
        Root<UserProfile> profile = query.from(UserProfile.class);
        Expression<UUID> friendUserId = friendUserId(
                cb,
                friendship,
                ownerId
        );

        query.select(friendUserId)
                .where(cb.and(
                        activeUserPredicate(cb, friendship, ownerId),
                        cb.equal(profile.get("userId"), friendUserId),
                        visibleToViewerPredicate(
                                cb,
                                query,
                                friendUserId,
                                viewerId
                        )
                ))
                .orderBy(
                        cb.desc(friendship.get("createdAt")),
                        cb.asc(friendship.get("id"))
                );

        TypedQuery<UUID> typedQuery = entityManager.createQuery(query)
                .setFirstResult(pageWindow.offset())
                .setMaxResults(pageWindow.fetchSize());
        List<UUID> rows = typedQuery.getResultList();
        boolean hasNext = rows.size() > pageable.getPageSize();
        List<UUID> content = hasNext
                ? List.copyOf(rows.subList(0, pageable.getPageSize()))
                : rows;

        return new SliceImpl<>(content, pageable, hasNext);
    }

    @Override
    public long countVisibleActiveFriendUserIds(
            UUID ownerId,
            UUID viewerId
    ) {
        Objects.requireNonNull(ownerId, "ownerId is required");
        Objects.requireNonNull(viewerId, "viewerId is required");

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Long> query = cb.createQuery(Long.class);
        Root<Friendship> friendship = query.from(Friendship.class);
        Root<UserProfile> profile = query.from(UserProfile.class);
        Expression<UUID> friendUserId = friendUserId(
                cb,
                friendship,
                ownerId
        );

        query.select(cb.count(friendship))
                .where(cb.and(
                        activeUserPredicate(cb, friendship, ownerId),
                        cb.equal(profile.get("userId"), friendUserId),
                        visibleToViewerPredicate(
                                cb,
                                query,
                                friendUserId,
                                viewerId
                        )
                ));

        return entityManager.createQuery(query).getSingleResult();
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

    @Override
    public Set<UUID> findActiveFriendIds(
            UUID viewerId,
            Collection<UUID> candidateIds
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Set<UUID> candidates = discoveryCandidates(candidateIds);
        if (candidates.isEmpty()) {
            return Set.of();
        }

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<UUID> query = cb.createQuery(UUID.class);
        Root<Friendship> friendship = query.from(Friendship.class);
        Expression<UUID> friendId = friendUserId(
                cb,
                friendship,
                viewerId
        );

        query.select(friendId)
                .where(cb.and(
                        activeUserPredicate(cb, friendship, viewerId),
                        friendId.in(candidates)
                ));

        return Set.copyOf(entityManager.createQuery(query).getResultList());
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

    private Expression<UUID> friendUserId(
            CriteriaBuilder cb,
            Root<Friendship> friendship,
            UUID ownerId
    ) {
        return cb.<UUID>selectCase()
                .when(
                        cb.equal(friendship.get("userLowId"), ownerId),
                        friendship.<UUID>get("userHighId")
                )
                .otherwise(friendship.<UUID>get("userLowId"));
    }

    private Predicate visibleToViewerPredicate(
            CriteriaBuilder cb,
            CriteriaQuery<?> query,
            Expression<UUID> memberId,
            UUID viewerId
    ) {
        Subquery<Integer> blocked = query.subquery(Integer.class);
        Root<UserBlock> block = blocked.from(UserBlock.class);
        Expression<UUID> blockerId = block.get("id").get("blockerId");
        Expression<UUID> blockedId = block.get("id").get("blockedId");
        blocked.select(cb.literal(1))
                .where(cb.or(
                        cb.and(
                                cb.equal(blockerId, viewerId),
                                cb.equal(blockedId, memberId)
                        ),
                        cb.and(
                                cb.equal(blockerId, memberId),
                                cb.equal(blockedId, viewerId)
                        )
                ));

        return cb.or(
                cb.equal(memberId, viewerId),
                cb.not(cb.exists(blocked))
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
