package com.ping.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

@Embeddable
public class PingRecipientId implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Column(name = "ping_id", nullable = false, updatable = false)
    private UUID pingId;

    @Column(name = "recipient_id", nullable = false, updatable = false)
    private UUID recipientId;

    protected PingRecipientId() {
    }

    public PingRecipientId(UUID pingId, UUID recipientId) {
        this.pingId = Objects.requireNonNull(pingId, "pingId is required");
        this.recipientId = Objects.requireNonNull(
                recipientId,
                "recipientId is required"
        );
    }

    public UUID getPingId() {
        return pingId;
    }

    public UUID getRecipientId() {
        return recipientId;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof PingRecipientId that)) {
            return false;
        }
        return Objects.equals(pingId, that.pingId)
                && Objects.equals(recipientId, that.recipientId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(pingId, recipientId);
    }
}
