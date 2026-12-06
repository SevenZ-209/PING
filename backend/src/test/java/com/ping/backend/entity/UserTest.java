package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserTest {

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant UPDATED_AT =
            Instant.parse("2026-01-02T00:00:00Z");

    @Test
    void updateDisplayName_validUnicode_normalizesBoundaryWhitespace() {
        User user = user();

        user.updateDisplayName("  Nguyễn  An  ", UPDATED_AT);

        assertThat(user.getDisplayName()).isEqualTo("Nguyễn  An");
        assertThat(user.getUpdatedAt()).isEqualTo(UPDATED_AT);
    }

    @Test
    void updateDisplayName_maximumUtf16Length_accepts() {
        User user = user();
        String maximum = "Đ".repeat(100);

        user.updateDisplayName(maximum, UPDATED_AT);

        assertThat(user.getDisplayName()).isEqualTo(maximum);
    }

    @Test
    void updateDisplayName_supplementaryCharactersCountUtf16Units() {
        User user = user();
        String maximum = "🚀".repeat(50);

        user.updateDisplayName(maximum, UPDATED_AT);

        assertThat(user.getDisplayName()).isEqualTo(maximum);
        assertThatThrownBy(() -> user.updateDisplayName(
                "🚀".repeat(51),
                UPDATED_AT.plusSeconds(1)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThat(user.getDisplayName()).isEqualTo(maximum);
        assertThat(user.getUpdatedAt()).isEqualTo(UPDATED_AT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t\n", "\u2003"})
    void updateDisplayName_blank_rejectsWithoutPartialMutation(String value) {
        User user = user();

        assertThatThrownBy(() ->
                user.updateDisplayName(value, UPDATED_AT)
        ).isInstanceOf(IllegalArgumentException.class);

        assertUnchanged(user);
    }

    @Test
    void updateDisplayName_oversized_rejectsWithoutPartialMutation() {
        User user = user();

        assertThatThrownBy(() -> user.updateDisplayName(
                "a".repeat(101),
                UPDATED_AT
        )).isInstanceOf(IllegalArgumentException.class);

        assertUnchanged(user);
    }

    @Test
    void updateDisplayName_valueEmptiedByTrim_rejectsWithoutMutation() {
        User user = user();
        String controlCharacters = "\u0000\u001f";
        assertThat(controlCharacters).isNotBlank();

        assertThatThrownBy(() -> user.updateDisplayName(
                controlCharacters,
                UPDATED_AT
        )).isInstanceOf(IllegalArgumentException.class);

        assertUnchanged(user);
    }

    @Test
    void updateDisplayName_invalidTimestamp_rejectsWithoutPartialMutation() {
        User user = user();

        assertThatThrownBy(() -> user.updateDisplayName(
                "Replacement",
                CREATED_AT.minusSeconds(1)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> user.updateDisplayName("Replacement", null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("now is required");

        assertUnchanged(user);
    }

    @Test
    void updateDisplayName_preservesUnrelatedAccountFields() {
        User user = user();

        user.updateDisplayName("Replacement", UPDATED_AT);

        assertThat(user.getId()).isEqualTo(uuid(1));
        assertThat(user.getEmail()).isEqualTo("actor@example.com");
        assertThat(user.getPasswordHash()).isEqualTo("password-hash");
        assertThat(user.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(user.getEmailVerifiedAt()).isEqualTo(CREATED_AT);
    }

    private static User user() {
        return new User(
                uuid(1),
                "actor@example.com",
                "password-hash",
                "Original",
                CREATED_AT,
                CREATED_AT,
                CREATED_AT
        );
    }

    private static void assertUnchanged(User user) {
        assertThat(user.getDisplayName()).isEqualTo("Original");
        assertThat(user.getUpdatedAt()).isEqualTo(CREATED_AT);
    }

    private static UUID uuid(long value) {
        return new UUID(0, value);
    }
}
