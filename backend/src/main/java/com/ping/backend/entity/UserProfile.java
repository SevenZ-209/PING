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
import java.util.regex.Pattern;

@Entity
@Table(name = "user_profiles")
public class UserProfile {

    private static final int USERNAME_MIN_LENGTH = 3;
    private static final int USERNAME_MAX_LENGTH = 24;
    private static final int BIO_MAX_LENGTH = 160;
    private static final int AVATAR_OBJECT_KEY_MAX_LENGTH = 512;

    private static final Pattern USERNAME_CHARACTERS =
            Pattern.compile("[a-z0-9._]+");

    private static final Pattern CONSECUTIVE_SEPARATORS =
            Pattern.compile("[._]{2}");

    @Id
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(
            name = "username",
            nullable = false,
            updatable = false,
            unique = true,
            length = USERNAME_MAX_LENGTH
    )
    private String username;

    @Column(name = "bio", length = BIO_MAX_LENGTH)
    private String bio;

    @Column(
            name = "avatar_object_key",
            length = AVATAR_OBJECT_KEY_MAX_LENGTH
    )
    private String avatarObjectKey;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "friend_list_visibility",
            nullable = false,
            length = 20
    )
    private FriendListVisibility friendListVisibility;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected UserProfile() {
    }

    private UserProfile(UUID userId, String username, Instant now) {
        this.userId = userId;
        this.username = username;
        this.friendListVisibility = FriendListVisibility.PRIVATE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static UserProfile create(
            UUID userId,
            String username,
            Instant now
    ) {
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(username, "username is required");
        Objects.requireNonNull(now, "now is required");
        validateUsername(username);

        return new UserProfile(userId, username, now);
    }

    public UUID getUserId() {
        return userId;
    }

    public String getUsername() {
        return username;
    }

    public String getBio() {
        return bio;
    }

    public String getAvatarObjectKey() {
        return avatarObjectKey;
    }

    public FriendListVisibility getFriendListVisibility() {
        return friendListVisibility;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void updateBio(String bio, Instant now) {
        validateMutationTime(now);

        String normalizedBio = normalizeBio(bio);

        this.bio = normalizedBio;
        this.updatedAt = now;
    }

    public static String normalizeBio(String bio) {
        String normalizedBio = isUnicodeBlank(bio) ? null : bio;
        validateCodePointLength(normalizedBio, BIO_MAX_LENGTH, "bio");
        return normalizedBio;
    }

    public void updateAvatarObjectKey(
            String avatarObjectKey,
            Instant now
    ) {
        validateMutationTime(now);

        if (avatarObjectKey != null && isUnicodeBlank(avatarObjectKey)) {
            throw new IllegalArgumentException(
                    "avatarObjectKey must not be blank"
            );
        }

        validateCodePointLength(
                avatarObjectKey,
                AVATAR_OBJECT_KEY_MAX_LENGTH,
                "avatarObjectKey"
        );

        this.avatarObjectKey = avatarObjectKey;
        this.updatedAt = now;
    }

    public void updateFriendListVisibility(
            FriendListVisibility visibility,
            Instant now
    ) {
        Objects.requireNonNull(visibility, "visibility is required");
        validateMutationTime(now);

        this.friendListVisibility = visibility;
        this.updatedAt = now;
    }

    public static void validateUsername(String username) {
        int length = username.length();

        if (length < USERNAME_MIN_LENGTH || length > USERNAME_MAX_LENGTH) {
            throw new IllegalArgumentException(
                    "username must contain between 3 and 24 characters"
            );
        }

        if (!USERNAME_CHARACTERS.matcher(username).matches()) {
            throw new IllegalArgumentException(
                    "username contains unsupported characters"
            );
        }

        if (!isAsciiLetterOrDigit(username.charAt(0))
                || !isAsciiLetterOrDigit(username.charAt(length - 1))) {
            throw new IllegalArgumentException(
                    "username must start and end with a letter or digit"
            );
        }

        if (CONSECUTIVE_SEPARATORS.matcher(username).find()) {
            throw new IllegalArgumentException(
                    "username must not contain consecutive separators"
            );
        }
    }

    private static boolean isAsciiLetterOrDigit(char character) {
        return character >= 'a' && character <= 'z'
                || character >= '0' && character <= '9';
    }

    private static boolean isUnicodeBlank(String value) {
        return value != null
                && (value.isEmpty() || value.codePoints().allMatch(
                codePoint -> Character.isWhitespace(codePoint)
                        || Character.isSpaceChar(codePoint)
        ));
    }

    private static void validateCodePointLength(
            String value,
            int maximumLength,
            String fieldName
    ) {
        if (value != null
                && value.codePointCount(0, value.length()) > maximumLength) {
            throw new IllegalArgumentException(
                    fieldName + " must not exceed "
                            + maximumLength + " Unicode code points"
            );
        }
    }

    private void validateMutationTime(Instant now) {
        Objects.requireNonNull(now, "now is required");

        if (now.isBefore(updatedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before updatedAt"
            );
        }
    }
}
