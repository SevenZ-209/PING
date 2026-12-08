package com.ping.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "ping_recipients")
public class PingRecipient {

    @EmbeddedId
    private PingRecipientId id;

    @Column(name = "friendship_id", nullable = false, updatable = false)
    private UUID friendshipId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected PingRecipient() {
    }

    private PingRecipient(
            PingRecipientId id,
            UUID friendshipId,
            Instant createdAt
    ) {
        this.id = id;
        this.friendshipId = friendshipId;
        this.createdAt = createdAt;
    }

    public static PingRecipient create(
            UUID pingId,
            UUID recipientId,
            UUID friendshipId,
            Instant now
    ) {
        PingRecipientId id = new PingRecipientId(pingId, recipientId);
        Objects.requireNonNull(friendshipId, "friendshipId is required");
        Objects.requireNonNull(now, "now is required");
        return new PingRecipient(id, friendshipId, now);
    }

    public PingRecipientId getId() {
        return id;
    }

    public UUID getFriendshipId() {
        return friendshipId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
