package com.ping.backend.repository.impl;

import com.ping.backend.repository.PingParticipantQueries;
import com.ping.backend.repository.PingParticipantState;
import com.ping.backend.repository.PingParticipationSummary;
import com.ping.backend.validation.PublicPaginationValidator;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PingParticipantQueriesImpl implements PingParticipantQueries {

    private static final String VALID_JOINED_SQL = """
            SELECT EXISTS (
                SELECT 1
                FROM ping_participants pp
                JOIN pings pg ON pg.id = pp.ping_id
                JOIN friendships f ON f.id = pp.friendship_id
                WHERE pp.ping_id = :pingId
                  AND pp.user_id = :userId
                  AND pp.user_id <> pg.creator_id
                  AND pp.status = 'JOINED'
                  AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
                  AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
                  AND f.ended_at IS NULL
                  AND NOT EXISTS (
                      SELECT 1
                      FROM user_blocks b
                      WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = pp.user_id)
                         OR (b.blocker_id = pp.user_id AND b.blocked_id = pg.creator_id)
                  )
            )
            """;

    private static final String VALID_PROTECTIVE_LEAVE_SQL = """
            SELECT EXISTS (
                SELECT 1
                FROM ping_participants pp
                JOIN pings pg ON pg.id = pp.ping_id
                JOIN friendships f ON f.id = pp.friendship_id
                WHERE pp.ping_id = :pingId
                  AND pp.user_id = :userId
                  AND pp.user_id <> pg.creator_id
                  AND pp.status IN ('JOINED', 'LEFT')
                  AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
                  AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
                  AND f.ended_at IS NULL
                  AND NOT EXISTS (
                      SELECT 1
                      FROM user_blocks b
                      WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = pp.user_id)
                         OR (b.blocker_id = pp.user_id AND b.blocked_id = pg.creator_id)
                  )
            )
            """;

    private static final String AUTHORITATIVE_FRIEND_SEAT_COUNT_SQL = """
            SELECT COUNT(*)
            FROM ping_participants pp
            JOIN pings pg ON pg.id = pp.ping_id
            JOIN friendships f ON f.id = pp.friendship_id
            WHERE pp.ping_id = :pingId
              AND pp.user_id <> pg.creator_id
              AND pp.status = 'JOINED'
              AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
              AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
              AND f.ended_at IS NULL
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks b
                  WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = pp.user_id)
                     OR (b.blocker_id = pp.user_id AND b.blocked_id = pg.creator_id)
              )
            """;

    private static final String VISIBLE_JOINERS_PREDICATE = """
            FROM ping_participants pp
            JOIN pings pg ON pg.id = pp.ping_id
            JOIN friendships f ON f.id = pp.friendship_id
            JOIN users u ON u.id = pp.user_id
            JOIN user_profiles up ON up.user_id = u.id
            WHERE pp.ping_id = :pingId
              AND pp.user_id <> pg.creator_id
              AND pp.status = 'JOINED'
              AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
              AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
              AND f.ended_at IS NULL
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks b
                  WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = pp.user_id)
                     OR (b.blocker_id = pp.user_id AND b.blocked_id = pg.creator_id)
              )
              AND u.email_verified_at IS NOT NULL
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks bv
                  WHERE (bv.blocker_id = :viewerId AND bv.blocked_id = pp.user_id)
                     OR (bv.blocker_id = pp.user_id AND bv.blocked_id = :viewerId)
              )
            """;

    private static final String VISIBLE_JOINER_COUNT_SQL =
            "SELECT COUNT(*) " + VISIBLE_JOINERS_PREDICATE;

    private static final String VISIBLE_JOINER_IDS_SQL =
            "SELECT pp.user_id " + VISIBLE_JOINERS_PREDICATE
                    + " ORDER BY pp.joined_at ASC, pp.user_id ASC";

    private static final String BATCH_PARTICIPATION_SUMMARIES_SQL = """
            SELECT pg.id AS ping_id,
                   COALESCE(SUM(CASE WHEN s.is_valid THEN 1 ELSE 0 END), 0) AS authoritative_friend_seats,
                   COALESCE(SUM(CASE WHEN s.is_visible THEN 1 ELSE 0 END), 0) AS visible_joiner_count,
                   COALESCE(BOOL_OR(s.is_valid AND s.participant_id = ?), FALSE) AS joined_by_viewer
            FROM pings pg
            LEFT JOIN LATERAL (
                SELECT pp.user_id AS participant_id,
                       (
                           EXISTS (
                               SELECT 1
                               FROM friendships f
                               WHERE f.id = pp.friendship_id
                                 AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
                                 AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
                                 AND f.ended_at IS NULL
                           )
                           AND NOT EXISTS (
                               SELECT 1
                               FROM user_blocks bc
                               WHERE (bc.blocker_id = pg.creator_id AND bc.blocked_id = pp.user_id)
                                  OR (bc.blocker_id = pp.user_id AND bc.blocked_id = pg.creator_id)
                           )
                       ) AS is_valid,
                       (
                           EXISTS (
                               SELECT 1
                               FROM friendships f
                               WHERE f.id = pp.friendship_id
                                 AND f.user_low_id = LEAST(pg.creator_id, pp.user_id)
                                 AND f.user_high_id = GREATEST(pg.creator_id, pp.user_id)
                                 AND f.ended_at IS NULL
                           )
                           AND NOT EXISTS (
                               SELECT 1
                               FROM user_blocks bc
                               WHERE (bc.blocker_id = pg.creator_id AND bc.blocked_id = pp.user_id)
                                  OR (bc.blocker_id = pp.user_id AND bc.blocked_id = pg.creator_id)
                           )
                           AND EXISTS (
                               SELECT 1
                               FROM users u
                               JOIN user_profiles up ON up.user_id = u.id
                               WHERE u.id = pp.user_id
                                 AND u.email_verified_at IS NOT NULL
                           )
                           AND NOT EXISTS (
                               SELECT 1
                               FROM user_blocks bv
                               WHERE (bv.blocker_id = ? AND bv.blocked_id = pp.user_id)
                                  OR (bv.blocker_id = pp.user_id AND bv.blocked_id = ?)
                           )
                       ) AS is_visible
                FROM ping_participants pp
                WHERE pp.ping_id = pg.id
                  AND pp.user_id <> pg.creator_id
                  AND pp.status = 'JOINED'
            ) s ON TRUE
            WHERE pg.id = ANY (?)
            GROUP BY pg.id
            ORDER BY pg.id ASC
            """;

    private final EntityManager entityManager;

    public PingParticipantQueriesImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public Optional<PingParticipantState> findRawParticipationState(
            UUID pingId,
            UUID userId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(userId, "userId is required");

        return Optional.ofNullable(entityManager.createQuery("""
                SELECT new com.ping.backend.repository.PingParticipantState(
                    p.id,
                    p.friendshipId,
                    p.status
                )
                FROM PingParticipant p
                WHERE p.pingId = :pingId
                  AND p.userId = :userId
                """, PingParticipantState.class)
                .setParameter("pingId", pingId)
                .setParameter("userId", userId)
                .getSingleResultOrNull());
    }

    @Override
    public boolean existsValidJoinedParticipation(UUID pingId, UUID userId) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(userId, "userId is required");

        Object result = entityManager.createNativeQuery(VALID_JOINED_SQL)
                .setParameter("pingId", pingId)
                .setParameter("userId", userId)
                .getSingleResult();
        return Boolean.TRUE.equals(result);
    }

    @Override
    public boolean existsValidParticipationForProtectiveLeave(
            UUID pingId,
            UUID userId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(userId, "userId is required");

        Object result = entityManager.createNativeQuery(VALID_PROTECTIVE_LEAVE_SQL)
                .setParameter("pingId", pingId)
                .setParameter("userId", userId)
                .getSingleResult();
        return Boolean.TRUE.equals(result);
    }

    @Override
    public long countAuthoritativeOccupiedFriendSeats(UUID pingId) {
        Objects.requireNonNull(pingId, "pingId is required");

        Number count = (Number) entityManager
                .createNativeQuery(AUTHORITATIVE_FRIEND_SEAT_COUNT_SQL)
                .setParameter("pingId", pingId)
                .getSingleResult();
        return count.longValue();
    }

    @Override
    public long countVisibleJoiners(UUID pingId, UUID viewerId) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(viewerId, "viewerId is required");

        Number count = (Number) entityManager
                .createNativeQuery(VISIBLE_JOINER_COUNT_SQL)
                .setParameter("pingId", pingId)
                .setParameter("viewerId", viewerId)
                .getSingleResult();
        return count.longValue();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Slice<UUID> findVisibleJoinerUserIds(
            UUID pingId,
            UUID viewerId,
            Pageable pageable
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(viewerId, "viewerId is required");
        PageWindow pageWindow = validatePageable(pageable);

        List<UUID> rows = entityManager.createNativeQuery(VISIBLE_JOINER_IDS_SQL)
                .setParameter("pingId", pingId)
                .setParameter("viewerId", viewerId)
                .setFirstResult(pageWindow.offset())
                .setMaxResults(pageWindow.fetchSize())
                .getResultList();

        boolean hasNext = rows.size() > pageable.getPageSize();
        List<UUID> content = hasNext
                ? List.copyOf(rows.subList(0, pageable.getPageSize()))
                : rows;
        return new SliceImpl<>(content, pageable, hasNext);
    }

    @Override
    public List<PingParticipationSummary> findParticipationSummaries(
            Collection<UUID> pingIds,
            UUID viewerId
    ) {
        Objects.requireNonNull(pingIds, "pingIds is required");
        Objects.requireNonNull(viewerId, "viewerId is required");

        if (pingIds.size() > PublicPaginationValidator.MAXIMUM_SIZE) {
            throw new IllegalArgumentException(
                    "pingIds must contain at most "
                            + PublicPaginationValidator.MAXIMUM_SIZE
                            + " values"
            );
        }
        if (pingIds.isEmpty()) {
            return List.of();
        }

        LinkedHashSet<UUID> uniquePingIds = new LinkedHashSet<>();
        for (UUID pingId : pingIds) {
            uniquePingIds.add(Objects.requireNonNull(
                    pingId,
                    "pingId is required"
            ));
        }

        Map<UUID, PingParticipationSummary> byPingId = entityManager
                .unwrap(Session.class)
                .doReturningWork(connection -> {
                    Array pingIdArray = connection.createArrayOf(
                            "uuid",
                            uniquePingIds.toArray(new UUID[0])
                    );
                    try (PreparedStatement statement = connection.prepareStatement(
                            BATCH_PARTICIPATION_SUMMARIES_SQL
                    )) {
                        statement.setObject(1, viewerId);
                        statement.setObject(2, viewerId);
                        statement.setObject(3, viewerId);
                        statement.setArray(4, pingIdArray);

                        try (ResultSet rs = statement.executeQuery()) {
                            Map<UUID, PingParticipationSummary> summaries =
                                    new LinkedHashMap<>();
                            while (rs.next()) {
                                UUID pingId = rs.getObject("ping_id", UUID.class);
                                long authoritativeSeats = rs.getLong(
                                        "authoritative_friend_seats"
                                );
                                long visibleJoiners = rs.getLong(
                                        "visible_joiner_count"
                                );
                                boolean joinedByViewer = rs.getBoolean(
                                        "joined_by_viewer"
                                );
                                summaries.put(pingId, new PingParticipationSummary(
                                        pingId,
                                        authoritativeSeats,
                                        visibleJoiners,
                                        joinedByViewer
                                ));
                            }
                            return summaries;
                        }
                    } finally {
                        pingIdArray.free();
                    }
                });

        List<PingParticipationSummary> ordered = new ArrayList<>(byPingId.size());
        for (UUID pingId : uniquePingIds) {
            PingParticipationSummary summary = byPingId.get(pingId);
            if (summary != null) {
                ordered.add(summary);
            }
        }
        return List.copyOf(ordered);
    }

    private static PageWindow validatePageable(Pageable pageable) {
        Objects.requireNonNull(pageable, "pageable is required");

        if (pageable.isUnpaged()) {
            throw new IllegalArgumentException("pageable must be paged");
        }
        if (pageable.getSort().isSorted()) {
            throw new IllegalArgumentException("pageable sort is not supported");
        }

        long offset = pageable.getOffset();
        if (offset < 0) {
            throw new IllegalArgumentException("pageable offset must not be negative");
        }
        if (offset > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("pageable offset exceeds the JPA limit");
        }

        int pageSize = pageable.getPageSize();
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageable size must be positive");
        }
        if (pageSize == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("pageable size exceeds the JPA fetch limit");
        }

        return new PageWindow(Math.toIntExact(offset), Math.addExact(pageSize, 1));
    }

    private record PageWindow(int offset, int fetchSize) {
    }
}
