package com.ping.backend.repository.impl;

import com.ping.backend.entity.PingParticipant;
import com.ping.backend.repository.PingParticipantCommands;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PingParticipantCommandsImpl implements PingParticipantCommands {

    private final EntityManager entityManager;

    public PingParticipantCommandsImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void persist(PingParticipant participant) {
        Objects.requireNonNull(participant, "participant is required");
        entityManager.persist(participant);
    }

    @Override
    public Optional<PingParticipant> findManagedByPingIdAndUserId(
            UUID pingId,
            UUID userId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(userId, "userId is required");

        return Optional.ofNullable(entityManager.createQuery("""
                SELECT p
                FROM PingParticipant p
                WHERE p.pingId = :pingId
                  AND p.userId = :userId
                """, PingParticipant.class)
                .setParameter("pingId", pingId)
                .setParameter("userId", userId)
                .getSingleResultOrNull());
    }
}
