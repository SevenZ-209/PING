package com.ping.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

@Embeddable
public class UserBlockId implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Column(name = "blocker_id", nullable = false, updatable = false)
    private UUID blockerId;

    @Column(name = "blocked_id", nullable = false, updatable = false)
    private UUID blockedId;

    protected UserBlockId() {
    }

    public UserBlockId(UUID blockerId, UUID blockedId) {
        this.blockerId = Objects.requireNonNull(
                blockerId,
                "blockerId is required"
        );
        this.blockedId = Objects.requireNonNull(
                blockedId,
                "blockedId is required"
        );

        if (blockerId.equals(blockedId)) {
            throw new IllegalArgumentException(
                    "blockerId and blockedId must be different"
            );
        }
    }

    public UUID getBlockerId() {
        return blockerId;
    }

    public UUID getBlockedId() {
        return blockedId;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof UserBlockId that)) {
            return false;
        }
        return Objects.equals(blockerId, that.blockerId)
                && Objects.equals(blockedId, that.blockedId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(blockerId, blockedId);
    }
}
