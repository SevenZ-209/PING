package com.ping.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "friendships")
public class Friendship {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_low_id", nullable = false, updatable = false)
    private UUID userLowId;

    @Column(name = "user_high_id", nullable = false, updatable = false)
    private UUID userHighId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Column(name = "ended_by")
    private UUID endedBy;

    @Enumerated(EnumType.STRING)
    @Column(name = "end_reason", length = 20)
    private FriendshipEndReason endReason;

    protected Friendship() {
    }

    private Friendship(UUID id, UserPair pair, Instant now) {
        this.id = id;
        this.userLowId = pair.lowId();
        this.userHighId = pair.highId();
        this.createdAt = now;
    }

    public static Friendship create(
            UUID id,
            UUID firstUserId,
            UUID secondUserId,
            Instant now
    ) {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(firstUserId, "firstUserId is required");
        Objects.requireNonNull(secondUserId, "secondUserId is required");
        Objects.requireNonNull(now, "now is required");

        UserPair pair = UserPair.of(firstUserId, secondUserId);
        return new Friendship(id, pair, now);
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserLowId() {
        return userLowId;
    }

    public UUID getUserHighId() {
        return userHighId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }

    public UUID getEndedBy() {
        return endedBy;
    }

    public FriendshipEndReason getEndReason() {
        return endReason;
    }

    public boolean isActive() {
        return endedAt == null;
    }

    public void end(
            UUID endedBy,
            FriendshipEndReason reason,
            Instant now
    ) {
        Objects.requireNonNull(endedBy, "endedBy is required");
        Objects.requireNonNull(reason, "reason is required");
        Objects.requireNonNull(now, "now is required");

        if (!isActive()) {
            throw new IllegalStateException("Friendship is already ended");
        }

        if (!endedBy.equals(userLowId) && !endedBy.equals(userHighId)) {
            throw new IllegalArgumentException(
                    "endedBy must belong to the friendship"
            );
        }

        if (now.isBefore(createdAt)) {
            throw new IllegalArgumentException(
                    "endedAt must not be before createdAt"
            );
        }

        this.endedAt = now;
        this.endedBy = endedBy;
        this.endReason = reason;
    }
}
