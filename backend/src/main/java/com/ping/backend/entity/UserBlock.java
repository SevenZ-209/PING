package com.ping.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "user_blocks")
public class UserBlock {

    @EmbeddedId
    private UserBlockId id;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected UserBlock() {
    }

    private UserBlock(UserBlockId id, Instant now) {
        this.id = id;
        this.createdAt = now;
    }

    public static UserBlock create(
            UUID blockerId,
            UUID blockedId,
            Instant now
    ) {
        UserBlockId id = new UserBlockId(blockerId, blockedId);
        Objects.requireNonNull(now, "now is required");
        return new UserBlock(id, now);
    }

    public UserBlockId getId() {
        return id;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
