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
@Table(name = "friend_requests")
public class FriendRequest {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "requester_id", nullable = false, updatable = false)
    private UUID requesterId;

    @Column(name = "recipient_id", nullable = false, updatable = false)
    private UUID recipientId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private FriendRequestStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    protected FriendRequest() {
    }

    private FriendRequest(
            UUID id,
            UUID requesterId,
            UUID recipientId,
            Instant now
    ) {
        this.id = id;
        this.requesterId = requesterId;
        this.recipientId = recipientId;
        this.status = FriendRequestStatus.PENDING;
        this.createdAt = now;
    }

    public static FriendRequest create(
            UUID id,
            UUID requesterId,
            UUID recipientId,
            Instant now
    ) {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(requesterId, "requesterId is required");
        Objects.requireNonNull(recipientId, "recipientId is required");
        Objects.requireNonNull(now, "now is required");

        if (requesterId.equals(recipientId)) {
            throw new IllegalArgumentException(
                    "requesterId and recipientId must be different"
            );
        }

        return new FriendRequest(id, requesterId, recipientId, now);
    }

    public UUID getId() {
        return id;
    }

    public UUID getRequesterId() {
        return requesterId;
    }

    public UUID getRecipientId() {
        return recipientId;
    }

    public FriendRequestStatus getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public boolean isPending() {
        return status == FriendRequestStatus.PENDING;
    }

    public void accept(Instant now) {
        transitionTo(FriendRequestStatus.ACCEPTED, now);
    }

    public void decline(Instant now) {
        transitionTo(FriendRequestStatus.DECLINED, now);
    }

    public void cancel(Instant now) {
        transitionTo(FriendRequestStatus.CANCELLED, now);
    }

    public void markBlocked(Instant now) {
        transitionTo(FriendRequestStatus.BLOCKED, now);
    }

    private void transitionTo(
            FriendRequestStatus terminalStatus,
            Instant now
    ) {
        Objects.requireNonNull(now, "now is required");

        if (!isPending()) {
            throw new IllegalStateException(
                    "Friend request is already resolved"
            );
        }

        if (now.isBefore(createdAt)) {
            throw new IllegalArgumentException(
                    "resolvedAt must not be before createdAt"
            );
        }

        this.status = terminalStatus;
        this.resolvedAt = now;
    }
}
