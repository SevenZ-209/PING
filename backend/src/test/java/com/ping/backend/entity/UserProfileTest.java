package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserProfileTest {

    private static final UUID USER_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    private static final Instant LATER =
            Instant.parse("2026-01-01T00:01:00.123456Z");

    @Test
    void create_validData_createsInitialProfile() {
        UserProfile profile = createProfile();

        assertThat(profile.getUserId()).isEqualTo(USER_ID);
        assertThat(profile.getUsername()).isEqualTo("ping.user");
        assertThat(profile.getBio()).isNull();
        assertThat(profile.getAvatarObjectKey()).isNull();
        assertThat(profile.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.PRIVATE);
        assertThat(profile.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(profile.getUpdatedAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void create_nullUserId_rejects() {
        assertThatThrownBy(() -> UserProfile.create(
                null,
                "ping.user",
                CREATED_AT
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("userId is required");
    }

    @Test
    void create_nullUsername_rejects() {
        assertThatThrownBy(() -> UserProfile.create(
                USER_ID,
                null,
                CREATED_AT
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("username is required");
    }

    @Test
    void create_nullTime_rejects() {
        assertThatThrownBy(() -> UserProfile.create(
                USER_ID,
                "ping.user",
                null
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("now is required");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "abc",
            "abcdefghijklmnopqrstuvwx",
            "ping.user",
            "ping_user",
            "p1.n2_g3"
    })
    void create_validUsername_accepts(String username) {
        UserProfile profile = UserProfile.create(
                USER_ID,
                username,
                CREATED_AT
        );

        assertThat(profile.getUsername()).isEqualTo(username);
    }

    static Stream<Arguments> invalidUsernames() {
        return Stream.of(
                Arguments.of("ab", "too short"),
                Arguments.of("a".repeat(25), "too long"),
                Arguments.of("Ping", "uppercase"),
                Arguments.of("tên", "Unicode"),
                Arguments.of("ping user", "whitespace"),
                Arguments.of("@ping", "at prefix"),
                Arguments.of(".ping", "leading dot"),
                Arguments.of("_ping", "leading underscore"),
                Arguments.of("ping.", "trailing dot"),
                Arguments.of("ping_", "trailing underscore"),
                Arguments.of("ping..user", "consecutive dots"),
                Arguments.of("ping__user", "consecutive underscores"),
                Arguments.of("ping._user", "mixed separators"),
                Arguments.of("ping_.user", "reverse mixed separators"),
                Arguments.of(" ping ", "would require trimming"),
                Arguments.of("PING", "would require lowercasing")
        );
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("invalidUsernames")
    void create_invalidUsername_rejectsWithoutNormalization(
            String username,
            String description
    ) {
        assertThatThrownBy(() -> UserProfile.create(
                USER_ID,
                username,
                CREATED_AT
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void updateBio_validValue_setsBioAndTimestamp() {
        UserProfile profile = createProfile();

        profile.updateBio("Ready for coffee", LATER);

        assertThat(profile.getBio()).isEqualTo("Ready for coffee");
        assertThat(profile.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void updateBio_null_clearsBio() {
        UserProfile profile = createProfile();
        profile.updateBio("Existing bio", LATER);
        Instant clearTime = LATER.plusSeconds(1);

        profile.updateBio(null, clearTime);

        assertThat(profile.getBio()).isNull();
        assertThat(profile.getUpdatedAt()).isEqualTo(clearTime);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t\n", "\u2003", "\u00a0"})
    void updateBio_unicodeBlankValue_normalizesToNull(String bio) {
        UserProfile profile = createProfile();

        profile.updateBio(bio, LATER);

        assertThat(profile.getBio()).isNull();
        assertThat(profile.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void updateBio_maximumLength_accepts() {
        UserProfile profile = createProfile();
        String bio = "a".repeat(160);

        profile.updateBio(bio, LATER);

        assertThat(profile.getBio()).isEqualTo(bio);
    }

    @Test
    void updateBio_oversizedValue_rejectsAndPreservesState() {
        UserProfile profile = createProfile();

        assertThatThrownBy(() -> profile.updateBio(
                "a".repeat(161),
                LATER
        )).isInstanceOf(IllegalArgumentException.class);

        assertInitialMutableState(profile);
    }

    @Test
    void updateBio_supplementaryCodePointBoundary_countsCodePoints() {
        UserProfile profile = createProfile();
        String emoji = "\uD83D\uDE80";
        String maximumBio = emoji.repeat(160);

        profile.updateBio(maximumBio, LATER);

        assertThat(profile.getBio()).isEqualTo(maximumBio);

        assertThatThrownBy(() -> profile.updateBio(
                emoji.repeat(161),
                LATER.plusSeconds(1)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThat(profile.getBio()).isEqualTo(maximumBio);
        assertThat(profile.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void updateBio_nonblankContent_preservesExactValue() {
        UserProfile profile = createProfile();
        String bio = "  Cà phê? 🚀  ";

        profile.updateBio(bio, LATER);

        assertThat(profile.getBio()).isEqualTo(bio);
    }

    @Test
    void updateAvatarObjectKey_validValue_setsKeyAndTimestamp() {
        UserProfile profile = createProfile();

        profile.updateAvatarObjectKey("avatars/user-1.png", LATER);

        assertThat(profile.getAvatarObjectKey())
                .isEqualTo("avatars/user-1.png");
        assertThat(profile.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void updateAvatarObjectKey_null_clearsKey() {
        UserProfile profile = createProfile();
        profile.updateAvatarObjectKey("avatars/user-1.png", LATER);
        Instant clearTime = LATER.plusSeconds(1);

        profile.updateAvatarObjectKey(null, clearTime);

        assertThat(profile.getAvatarObjectKey()).isNull();
        assertThat(profile.getUpdatedAt()).isEqualTo(clearTime);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t\n", "\u2003", "\u00a0"})
    void updateAvatarObjectKey_unicodeBlankValue_rejectsAndPreservesState(
            String avatarObjectKey
    ) {
        UserProfile profile = createProfile();

        assertThatThrownBy(() -> profile.updateAvatarObjectKey(
                avatarObjectKey,
                LATER
        )).isInstanceOf(IllegalArgumentException.class);

        assertInitialMutableState(profile);
    }

    @Test
    void updateAvatarObjectKey_maximumLength_accepts() {
        UserProfile profile = createProfile();
        String objectKey = "a".repeat(512);

        profile.updateAvatarObjectKey(objectKey, LATER);

        assertThat(profile.getAvatarObjectKey()).isEqualTo(objectKey);
    }

    @Test
    void updateAvatarObjectKey_oversizedValue_rejectsAndPreservesState() {
        UserProfile profile = createProfile();

        assertThatThrownBy(() -> profile.updateAvatarObjectKey(
                "a".repeat(513),
                LATER
        )).isInstanceOf(IllegalArgumentException.class);

        assertInitialMutableState(profile);
    }

    @Test
    void updateAvatarObjectKey_supplementaryBoundary_countsCodePoints() {
        UserProfile profile = createProfile();
        String emoji = "\uD83D\uDE80";
        String maximumKey = emoji.repeat(512);

        profile.updateAvatarObjectKey(maximumKey, LATER);

        assertThat(profile.getAvatarObjectKey()).isEqualTo(maximumKey);

        assertThatThrownBy(() -> profile.updateAvatarObjectKey(
                emoji.repeat(513),
                LATER.plusSeconds(1)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThat(profile.getAvatarObjectKey()).isEqualTo(maximumKey);
        assertThat(profile.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void updateAvatarObjectKey_nonblankContent_preservesExactValue() {
        UserProfile profile = createProfile();
        String objectKey = "  avatars/user-1  ";

        profile.updateAvatarObjectKey(objectKey, LATER);

        assertThat(profile.getAvatarObjectKey()).isEqualTo(objectKey);
    }

    @ParameterizedTest
    @EnumSource(FriendListVisibility.class)
    void updateFriendListVisibility_approvedValue_updatesVisibility(
            FriendListVisibility visibility
    ) {
        UserProfile profile = createProfile();

        profile.updateFriendListVisibility(visibility, LATER);

        assertThat(profile.getFriendListVisibility()).isEqualTo(visibility);
        assertThat(profile.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    void updateFriendListVisibility_null_rejectsAndPreservesState() {
        UserProfile profile = createProfile();

        assertThatThrownBy(() -> profile.updateFriendListVisibility(
                null,
                LATER
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("visibility is required");

        assertInitialMutableState(profile);
    }

    @Test
    void mutations_preserveCreatedAt() {
        UserProfile profile = createProfile();

        profile.updateBio("Bio", LATER);
        profile.updateAvatarObjectKey("avatars/user-1", LATER.plusSeconds(1));
        profile.updateFriendListVisibility(
                FriendListVisibility.PUBLIC,
                LATER.plusSeconds(2)
        );

        assertThat(profile.getCreatedAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void mutation_equalTimestamp_accepts() {
        UserProfile profile = createProfile();

        profile.updateBio("Bio", CREATED_AT);
        profile.updateAvatarObjectKey("avatars/user-1", CREATED_AT);
        profile.updateFriendListVisibility(
                FriendListVisibility.FRIENDS_ONLY,
                CREATED_AT
        );

        assertThat(profile.getBio()).isEqualTo("Bio");
        assertThat(profile.getAvatarObjectKey())
                .isEqualTo("avatars/user-1");
        assertThat(profile.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.FRIENDS_ONLY);
        assertThat(profile.getUpdatedAt()).isEqualTo(CREATED_AT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"bio", "avatar", "visibility"})
    void mutation_afterCreationButBeforeCurrentUpdate_rejectsAndPreservesState(
            String mutation
    ) {
        UserProfile profile = createProfile();
        populateProfile(profile);
        Instant backwardTime = LATER.minusSeconds(1);

        assertThatThrownBy(() -> applyMutation(
                profile,
                mutation,
                backwardTime
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("now must not be before updatedAt");

        assertPopulatedState(profile);
    }

    @Test
    void mutations_nullTimestamp_rejectAndPreserveState() {
        UserProfile profile = createProfile();

        assertThatThrownBy(() -> profile.updateBio("Bio", null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("now is required");
        assertThatThrownBy(() -> profile.updateAvatarObjectKey(
                "avatars/user-1",
                null
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("now is required");
        assertThatThrownBy(() -> profile.updateFriendListVisibility(
                FriendListVisibility.PUBLIC,
                null
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("now is required");

        assertInitialMutableState(profile);
    }

    private static UserProfile createProfile() {
        return UserProfile.create(USER_ID, "ping.user", CREATED_AT);
    }

    private static void populateProfile(UserProfile profile) {
        profile.updateBio("Existing bio", LATER);
        profile.updateAvatarObjectKey("avatars/existing.png", LATER);
        profile.updateFriendListVisibility(
                FriendListVisibility.PUBLIC,
                LATER
        );
    }

    private static void applyMutation(
            UserProfile profile,
            String mutation,
            Instant now
    ) {
        switch (mutation) {
            case "bio" -> profile.updateBio("Replacement bio", now);
            case "avatar" -> profile.updateAvatarObjectKey(
                    "avatars/replacement.png",
                    now
            );
            case "visibility" -> profile.updateFriendListVisibility(
                    FriendListVisibility.FRIENDS_ONLY,
                    now
            );
            default -> throw new IllegalArgumentException(
                    "Unknown mutation: " + mutation
            );
        }
    }

    private static void assertPopulatedState(UserProfile profile) {
        assertThat(profile.getBio()).isEqualTo("Existing bio");
        assertThat(profile.getAvatarObjectKey())
                .isEqualTo("avatars/existing.png");
        assertThat(profile.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.PUBLIC);
        assertThat(profile.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(profile.getUpdatedAt()).isEqualTo(LATER);
    }

    private static void assertInitialMutableState(UserProfile profile) {
        assertThat(profile.getBio()).isNull();
        assertThat(profile.getAvatarObjectKey()).isNull();
        assertThat(profile.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.PRIVATE);
        assertThat(profile.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(profile.getUpdatedAt()).isEqualTo(CREATED_AT);
    }
}
