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
@Table(name = "ping_participants")
public class PingParticipant {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "ping_id", nullable = false, updatable = false)
    private UUID pingId;

    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "friendship_id", nullable = false)
    private UUID friendshipId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PingParticipantStatus status;

    @Column(name = "joined_at", nullable = false)
    private Instant joinedAt;

    @Column(name = "left_at")
    private Instant leftAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PingParticipant() {
    }

    private PingParticipant(
            UUID id,
            UUID pingId,
            UUID userId,
            UUID friendshipId,
            Instant now
    ) {
        this.id = id;
        this.pingId = pingId;
        this.userId = userId;
        this.friendshipId = friendshipId;
        this.status = PingParticipantStatus.JOINED;
        this.joinedAt = now;
        this.leftAt = null;
        this.updatedAt = now;
    }

    public static PingParticipant join(
            UUID id,
            UUID pingId,
            UUID userId,
            UUID friendshipId,
            Instant now
    ) {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(friendshipId, "friendshipId is required");
        Objects.requireNonNull(now, "now is required");

        return new PingParticipant(id, pingId, userId, friendshipId, now);
    }

    public UUID getId() {
        return id;
    }

    public UUID getPingId() {
        return pingId;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getFriendshipId() {
        return friendshipId;
    }

    public PingParticipantStatus getStatus() {
        return status;
    }

    public Instant getJoinedAt() {
        return joinedAt;
    }

    public Instant getLeftAt() {
        return leftAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public boolean leave(Instant now) {
        Objects.requireNonNull(now, "now is required");

        if (status == PingParticipantStatus.LEFT) {
            return false;
        }
        if (now.isBefore(joinedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before joinedAt"
            );
        }
        if (now.isBefore(updatedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before updatedAt"
            );
        }

        this.status = PingParticipantStatus.LEFT;
        this.leftAt = now;
        this.updatedAt = now;
        return true;
    }

    public void rejoin(UUID activeFriendshipId, Instant now) {
        Objects.requireNonNull(
                activeFriendshipId,
                "activeFriendshipId is required"
        );
        Objects.requireNonNull(now, "now is required");

        if (status == PingParticipantStatus.JOINED
                && activeFriendshipId.equals(this.friendshipId)) {
            throw new IllegalStateException(
                    "Participant is already joined under this friendship generation"
            );
        }
        if (now.isBefore(updatedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before updatedAt"
            );
        }
        if (now.isBefore(joinedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before joinedAt"
            );
        }
        if (leftAt != null && now.isBefore(leftAt)) {
            throw new IllegalArgumentException(
                    "now must not be before leftAt"
            );
        }

        this.friendshipId = activeFriendshipId;
        this.status = PingParticipantStatus.JOINED;
        this.joinedAt = now;
        this.leftAt = null;
        this.updatedAt = now;
    }
}
