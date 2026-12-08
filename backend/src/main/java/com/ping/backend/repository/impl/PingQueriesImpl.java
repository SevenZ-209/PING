package com.ping.backend.repository.impl;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.repository.PingDetailCandidate;
import com.ping.backend.repository.PingFeedCandidate;
import com.ping.backend.repository.PingHeader;
import com.ping.backend.repository.PingQueries;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PingQueriesImpl implements PingQueries {

    private static final String ACTIVE_FEED_SQL = """
            SELECT pg.id,
                   pg.creator_id,
                   pg.title,
                   pg.category,
                   pg.location_text,
                   pg.audience_type,
                   pg.starts_at,
                   pg.expires_at,
                   pg.created_at,
                   pg.max_participants
            FROM pings pg
            JOIN users cu ON cu.id = pg.creator_id
            JOIN user_profiles cp ON cp.user_id = cu.id
            WHERE cu.email_verified_at IS NOT NULL
              AND pg.status = 'ACTIVE'
              AND pg.created_at <= :now
              AND pg.expires_at > :now
              AND (
                  pg.creator_id = :viewerId
                  OR (
                      EXISTS (
                          SELECT 1
                          FROM friendships f
                          WHERE f.user_low_id = LEAST(pg.creator_id, :viewerId)
                            AND f.user_high_id = GREATEST(pg.creator_id, :viewerId)
                            AND f.ended_at IS NULL
                      )
                      AND NOT EXISTS (
                          SELECT 1
                          FROM user_blocks b
                          WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = :viewerId)
                             OR (b.blocker_id = :viewerId AND b.blocked_id = pg.creator_id)
                      )
                      AND (
                          pg.audience_type = 'ALL_FRIENDS'
                          OR (
                              pg.audience_type = 'SELECTED_FRIENDS'
                              AND EXISTS (
                                  SELECT 1
                                  FROM ping_recipients r
                                  JOIN friendships rf ON rf.id = r.friendship_id
                                  WHERE r.ping_id = pg.id
                                    AND r.recipient_id = :viewerId
                                    AND rf.user_low_id = LEAST(pg.creator_id, :viewerId)
                                    AND rf.user_high_id = GREATEST(pg.creator_id, :viewerId)
                                    AND rf.ended_at IS NULL
                              )
                          )
                      )
                  )
              )
            ORDER BY pg.created_at DESC, pg.id ASC
            """;

    private static final String DETAIL_SQL = """
            SELECT pg.id,
                   pg.creator_id,
                   pg.title,
                   pg.category,
                   pg.location_text,
                   pg.note,
                   pg.audience_type,
                   pg.starts_at,
                   pg.expires_at,
                   pg.max_participants,
                   pg.status,
                   pg.cancelled_at,
                   pg.created_at,
                   pg.updated_at
            FROM pings pg
            JOIN users cu ON cu.id = pg.creator_id
            JOIN user_profiles cp ON cp.user_id = cu.id
            WHERE pg.id = :pingId
              AND cu.email_verified_at IS NOT NULL
              AND (
                  pg.creator_id = :viewerId
                  OR (
                      EXISTS (
                          SELECT 1
                          FROM friendships f
                          WHERE f.user_low_id = LEAST(pg.creator_id, :viewerId)
                            AND f.user_high_id = GREATEST(pg.creator_id, :viewerId)
                            AND f.ended_at IS NULL
                      )
                      AND NOT EXISTS (
                          SELECT 1
                          FROM user_blocks b
                          WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = :viewerId)
                             OR (b.blocker_id = :viewerId AND b.blocked_id = pg.creator_id)
                      )
                      AND (
                          pg.audience_type = 'ALL_FRIENDS'
                          OR (
                              pg.audience_type = 'SELECTED_FRIENDS'
                              AND EXISTS (
                                  SELECT 1
                                  FROM ping_recipients r
                                  JOIN friendships rf ON rf.id = r.friendship_id
                                  WHERE r.ping_id = pg.id
                                    AND r.recipient_id = :viewerId
                                    AND rf.user_low_id = LEAST(pg.creator_id, :viewerId)
                                    AND rf.user_high_id = GREATEST(pg.creator_id, :viewerId)
                                    AND rf.ended_at IS NULL
                              )
                          )
                      )
                      AND (
                          (
                              pg.status = 'ACTIVE'
                              AND pg.created_at <= :now
                              AND pg.expires_at > :now
                          )
                          OR (
                              (pg.status = 'CANCELLED' OR pg.expires_at <= :now)
                              AND EXISTS (
                                  SELECT 1
                                  FROM ping_participants pp
                                  JOIN friendships pf ON pf.id = pp.friendship_id
                                  WHERE pp.ping_id = pg.id
                                    AND pp.user_id = :viewerId
                                    AND pp.status = 'JOINED'
                                    AND pf.user_low_id = LEAST(pg.creator_id, :viewerId)
                                    AND pf.user_high_id = GREATEST(pg.creator_id, :viewerId)
                                    AND pf.ended_at IS NULL
                              )
                          )
                      )
                  )
              )
            """;

    private final EntityManager entityManager;

    public PingQueriesImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public Optional<PingHeader> findScalarHeaderById(UUID pingId) {
        Objects.requireNonNull(pingId, "pingId is required");

        return Optional.ofNullable(entityManager.createQuery("""
                SELECT new com.ping.backend.repository.PingHeader(
                    p.id,
                    p.creatorId,
                    p.audienceType,
                    p.status,
                    p.expiresAt,
                    p.maxParticipants
                )
                FROM Ping p
                WHERE p.id = :pingId
                """, PingHeader.class)
                .setParameter("pingId", pingId)
                .getSingleResultOrNull());
    }

    @Override
    @SuppressWarnings("unchecked")
    public Slice<PingFeedCandidate> findAuthorizedActiveFeed(
            UUID viewerId,
            Instant now,
            Pageable pageable
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(now, "now is required");
        PageWindow pageWindow = validatePageable(pageable);

        Query query = entityManager.createNativeQuery(ACTIVE_FEED_SQL)
                .setParameter("viewerId", viewerId)
                .setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .setFirstResult(pageWindow.offset())
                .setMaxResults(pageWindow.fetchSize());

        List<Object[]> rows = query.getResultList();
        boolean hasNext = rows.size() > pageable.getPageSize();
        List<Object[]> window = hasNext
                ? rows.subList(0, pageable.getPageSize())
                : rows;

        List<PingFeedCandidate> content = window.stream()
                .map(PingQueriesImpl::toFeedCandidate)
                .toList();
        return new SliceImpl<>(content, pageable, hasNext);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<PingDetailCandidate> findAuthorizedDetail(
            UUID pingId,
            UUID viewerId,
            Instant now
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(now, "now is required");

        List<Object[]> rows = entityManager.createNativeQuery(DETAIL_SQL)
                .setParameter("pingId", pingId)
                .setParameter("viewerId", viewerId)
                .setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .setMaxResults(1)
                .getResultList();

        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(toDetailCandidate(rows.get(0)));
    }

    private static PingFeedCandidate toFeedCandidate(Object[] row) {
        return new PingFeedCandidate(
                (UUID) row[0],
                (UUID) row[1],
                (String) row[2],
                PingCategory.valueOf((String) row[3]),
                (String) row[4],
                PingAudienceType.valueOf((String) row[5]),
                toInstant(row[6]),
                toInstant(row[7]),
                toInstant(row[8]),
                (Integer) row[9]
        );
    }

    private static PingDetailCandidate toDetailCandidate(Object[] row) {
        return new PingDetailCandidate(
                (UUID) row[0],
                (UUID) row[1],
                (String) row[2],
                PingCategory.valueOf((String) row[3]),
                (String) row[4],
                (String) row[5],
                PingAudienceType.valueOf((String) row[6]),
                toInstant(row[7]),
                toInstant(row[8]),
                (Integer) row[9],
                PingStatus.valueOf((String) row[10]),
                toInstant(row[11]),
                toInstant(row[12]),
                toInstant(row[13])
        );
    }

    private static Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        throw new IllegalStateException("Unsupported timestamp type: " + value.getClass());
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
