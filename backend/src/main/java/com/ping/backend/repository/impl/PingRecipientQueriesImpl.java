package com.ping.backend.repository.impl;

import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingRecipientId;
import com.ping.backend.repository.PingRecipientQueries;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PingRecipientQueriesImpl implements PingRecipientQueries {

    private static final String VALID_INVITATION_EXISTS_SQL = """
            SELECT EXISTS (
                SELECT 1
                FROM ping_recipients r
                JOIN pings pg ON pg.id = r.ping_id
                JOIN friendships f ON f.id = r.friendship_id
                WHERE r.ping_id = :pingId
                  AND pg.creator_id = :creatorId
                  AND r.recipient_id = :recipientId
                  AND pg.audience_type = 'SELECTED_FRIENDS'
                  AND r.recipient_id <> pg.creator_id
                  AND f.user_low_id = LEAST(pg.creator_id, r.recipient_id)
                  AND f.user_high_id = GREATEST(pg.creator_id, r.recipient_id)
                  AND f.ended_at IS NULL
                  AND NOT EXISTS (
                      SELECT 1
                      FROM user_blocks b
                      WHERE (b.blocker_id = pg.creator_id AND b.blocked_id = r.recipient_id)
                         OR (b.blocker_id = r.recipient_id AND b.blocked_id = pg.creator_id)
                  )
            )
            """;

    private final EntityManager entityManager;

    public PingRecipientQueriesImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public Optional<PingRecipient> findRawByPingIdAndRecipientId(
            UUID pingId,
            UUID recipientId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(recipientId, "recipientId is required");

        return Optional.ofNullable(entityManager.find(
                PingRecipient.class,
                new PingRecipientId(pingId, recipientId)
        ));
    }

    @Override
    public Optional<UUID> findRawFriendshipIdByPingIdAndRecipientId(
            UUID pingId,
            UUID recipientId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(recipientId, "recipientId is required");

        return Optional.ofNullable(entityManager.createQuery("""
                SELECT r.friendshipId
                FROM PingRecipient r
                WHERE r.id.pingId = :pingId
                  AND r.id.recipientId = :recipientId
                """, UUID.class)
                .setParameter("pingId", pingId)
                .setParameter("recipientId", recipientId)
                .getSingleResultOrNull());
    }

    @Override
    public boolean existsValidInvitation(
            UUID pingId,
            UUID creatorId,
            UUID recipientId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(recipientId, "recipientId is required");

        Object result = entityManager.createNativeQuery(VALID_INVITATION_EXISTS_SQL)
                .setParameter("pingId", pingId)
                .setParameter("creatorId", creatorId)
                .setParameter("recipientId", recipientId)
                .getSingleResult();
        return Boolean.TRUE.equals(result);
    }
}
