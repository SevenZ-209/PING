
package com.ping.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "users")
public class User {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "email", nullable = false, unique = true, length = 255)
    private String email;

    @Column(name = "password_hash")
    private String passwordHash;

    @Column(name = "display_name", nullable = false, length = 100)
    private String displayName;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "email_verified_at")
    private Instant emailVerifiedAt;

    protected User() {
    }

    public User(
            UUID id,
            String email,
            String passwordHash,
            String displayName,
            Instant createdAt,
            Instant updatedAt,
            Instant emailVerifiedAt
    ) {
        this.id = id;
        this.email = email;
        this.passwordHash = passwordHash;
        this.displayName = displayName;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.emailVerifiedAt = emailVerifiedAt;
    }

    public UUID getId() {
        return id;
    }

    public String getEmail() {
        return email;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public String getDisplayName() {
        return displayName;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getEmailVerifiedAt() {
        return emailVerifiedAt;
    }

    public void verifyEmail(Instant verifiedAt) {
        if (this.emailVerifiedAt != null) {
            return;
        }

        this.emailVerifiedAt = verifiedAt;
        this.updatedAt = verifiedAt;
    }

    public void updateDisplayName(String displayName, Instant now) {
        String normalizedDisplayName = normalizeDisplayName(displayName);
        Objects.requireNonNull(now, "now is required");
        if (now.isBefore(updatedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before updatedAt"
            );
        }

        this.displayName = normalizedDisplayName;
        this.updatedAt = now;
    }

    public static String normalizeDisplayName(String rawDisplayName) {
        if (rawDisplayName == null || rawDisplayName.isBlank()) {
            throw new IllegalArgumentException(
                    "displayName is required"
            );
        }

        String displayName = rawDisplayName.trim();
        if (displayName.isBlank()) {
            throw new IllegalArgumentException(
                    "displayName is required"
            );
        }
        if (displayName.length() > 100) {
            throw new IllegalArgumentException(
                    "displayName must not exceed 100 characters"
            );
        }
        return displayName;
    }

}
