package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PingTest {

    private static final UUID PING_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000101");

    private static final UUID CREATOR_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000102");

    private static final Instant CREATED_AT =
            Instant.parse("2026-05-01T10:15:30.123456Z");

    private static final Instant EXPIRES_AT =
            CREATED_AT.plus(Duration.ofHours(2));

    private Ping createValidPing(
            String title,
            PingCategory category,
            String locationText,
            String note,
            PingAudienceType audienceType,
            Instant startsAt,
            Instant expiresAt,
            Integer maxParticipants
    ) {
        return Ping.create(
                PING_ID,
                CREATOR_ID,
                title,
                category,
                locationText,
                note,
                audienceType,
                startsAt,
                expiresAt,
                maxParticipants,
                CREATED_AT
        );
    }

    @Test
    void create_immediateAndScheduledValidData_setsInitialStateAndNormalizesText() {
        Ping immediate = createValidPing(
                " \u00A0 Coffee Run \u2003 ",
                PingCategory.COFFEE,
                "\u00A0  \t ",
                " \n ",
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        );

        assertThat(immediate.getId()).isEqualTo(PING_ID);
        assertThat(immediate.getCreatorId()).isEqualTo(CREATOR_ID);
        assertThat(immediate.getTitle()).isEqualTo("Coffee Run");
        assertThat(immediate.getCategory()).isEqualTo(PingCategory.COFFEE);
        assertThat(immediate.getLocationText()).isNull();
        assertThat(immediate.getNote()).isNull();
        assertThat(immediate.getAudienceType()).isEqualTo(PingAudienceType.ALL_FRIENDS);
        assertThat(immediate.getStartsAt()).isNull();
        assertThat(immediate.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(immediate.getMaxParticipants()).isNull();
        assertThat(immediate.getStatus()).isEqualTo(PingStatus.ACTIVE);
        assertThat(immediate.getCancelledAt()).isNull();
        assertThat(immediate.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(immediate.getUpdatedAt()).isEqualTo(CREATED_AT);

        Instant scheduledTime = CREATED_AT.plus(Duration.ofMinutes(30));
        Ping scheduled = createValidPing(
                "Study Session",
                PingCategory.STUDY,
                " \u00A0 Library 3F \t ",
                " \u2003 Bring notes ",
                PingAudienceType.SELECTED_FRIENDS,
                scheduledTime,
                EXPIRES_AT,
                5
        );

        assertThat(scheduled.getStartsAt()).isEqualTo(scheduledTime);
        assertThat(scheduled.getLocationText()).isEqualTo("Library 3F");
        assertThat(scheduled.getNote()).isEqualTo("Bring notes");
        assertThat(scheduled.getMaxParticipants()).isEqualTo(5);
    }

    @ParameterizedTest
    @EnumSource(PingCategory.class)
    void create_allApprovedCategories_succeed(PingCategory category) {
        Ping ping = createValidPing(
                "Meetup",
                category,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        );

        assertThat(ping.getCategory()).isEqualTo(category);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 50})
    void create_capacityBoundaries_succeed(int capacity) {
        Ping ping = createValidPing(
                "Cap Ping",
                PingCategory.HANGOUT,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                capacity
        );

        assertThat(ping.getMaxParticipants()).isEqualTo(capacity);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 51})
    void create_invalidCapacity_rejects(int capacity) {
        assertThatThrownBy(() -> createValidPing(
                "Cap Ping",
                PingCategory.HANGOUT,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                capacity
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("maxParticipants must be between 2 and 50");
    }

    static Stream<Arguments> nullCreateArguments() {
        return Stream.of(
                Arguments.of(null, CREATOR_ID, "Title", PingCategory.OTHER, PingAudienceType.ALL_FRIENDS, EXPIRES_AT, CREATED_AT),
                Arguments.of(PING_ID, null, "Title", PingCategory.OTHER, PingAudienceType.ALL_FRIENDS, EXPIRES_AT, CREATED_AT),
                Arguments.of(PING_ID, CREATOR_ID, null, PingCategory.OTHER, PingAudienceType.ALL_FRIENDS, EXPIRES_AT, CREATED_AT),
                Arguments.of(PING_ID, CREATOR_ID, "Title", null, PingAudienceType.ALL_FRIENDS, EXPIRES_AT, CREATED_AT),
                Arguments.of(PING_ID, CREATOR_ID, "Title", PingCategory.OTHER, null, EXPIRES_AT, CREATED_AT),
                Arguments.of(PING_ID, CREATOR_ID, "Title", PingCategory.OTHER, PingAudienceType.ALL_FRIENDS, null, CREATED_AT),
                Arguments.of(PING_ID, CREATOR_ID, "Title", PingCategory.OTHER, PingAudienceType.ALL_FRIENDS, EXPIRES_AT, null)
        );
    }

    @ParameterizedTest
    @MethodSource("nullCreateArguments")
    void create_missingRequiredArguments_rejects(
            UUID id,
            UUID creatorId,
            String title,
            PingCategory category,
            PingAudienceType audienceType,
            Instant expiresAt,
            Instant now
    ) {
        assertThatThrownBy(() -> Ping.create(
                id,
                creatorId,
                title,
                category,
                null,
                null,
                audienceType,
                null,
                expiresAt,
                null,
                now
        )).isInstanceOf(NullPointerException.class);
    }

    @Test
    void create_unicodeCodePointsAndBlankBoundaries_enforceExactLimits() {
        String maxSupplementaryTitle = "\uD83D\uDE00".repeat(80);
        String overSupplementaryTitle = "\uD83D\uDE00".repeat(81);
        String maxLocation = "\uD83C\uDF55".repeat(100);
        String overLocation = "\uD83C\uDF55".repeat(101);
        String maxNote = "\uD83C\uDFAE".repeat(200);
        String overNote = "\uD83C\uDFAE".repeat(201);

        Ping valid = createValidPing(
                maxSupplementaryTitle,
                PingCategory.FOOD,
                maxLocation,
                maxNote,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        );
        assertThat(valid.getTitle()).isEqualTo(maxSupplementaryTitle);
        assertThat(valid.getLocationText()).isEqualTo(maxLocation);
        assertThat(valid.getNote()).isEqualTo(maxNote);

        assertThatThrownBy(() -> createValidPing(
                " \u00A0\u2003\t ",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> createValidPing(
                overSupplementaryTitle,
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> createValidPing(
                "Valid",
                PingCategory.OTHER,
                overLocation,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> createValidPing(
                "Valid",
                PingCategory.OTHER,
                null,
                overNote,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void create_lifetimeAndScheduleBoundaries_enforceExactElapsedMicrosecondLimits() {
        Instant minExpiry = CREATED_AT.plus(Duration.ofMinutes(15));
        Instant maxExpiry = CREATED_AT.plus(Duration.ofHours(24));

        createValidPing(
                "Min Lifetime",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                CREATED_AT.minusSeconds(60),
                minExpiry,
                null
        );

        createValidPing(
                "Max Lifetime",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                maxExpiry,
                maxExpiry,
                null
        );

        assertThatThrownBy(() -> createValidPing(
                "Too Short",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                minExpiry.minusNanos(1000),
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> createValidPing(
                "Too Long",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                maxExpiry.plusNanos(1000),
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> createValidPing(
                "Too Early",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                CREATED_AT.minusSeconds(60).minusNanos(1000),
                EXPIRES_AT,
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> createValidPing(
                "After Expiry",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                EXPIRES_AT.plusNanos(1000),
                EXPIRES_AT,
                null
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lifecycle_evaluatesDerivedStatusWithoutMutatingPersistedState() {
        Ping ping = createValidPing(
                "Lifecycle",
                PingCategory.SPORTS,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        );

        assertThat(ping.effectiveStatus(CREATED_AT)).isEqualTo(PingEffectiveStatus.ACTIVE);
        assertThat(ping.effectiveStatus(EXPIRES_AT.minusNanos(1000)))
                .isEqualTo(PingEffectiveStatus.ACTIVE);
        assertThat(ping.effectiveStatus(EXPIRES_AT)).isEqualTo(PingEffectiveStatus.EXPIRED);
        assertThat(ping.effectiveStatus(EXPIRES_AT.plusSeconds(1)))
                .isEqualTo(PingEffectiveStatus.EXPIRED);
        assertThat(ping.isEffectivelyActive(CREATED_AT)).isTrue();
        assertThat(ping.isEffectivelyActive(CREATED_AT.minusNanos(1000))).isFalse();
        assertThat(ping.isEffectivelyActive(EXPIRES_AT)).isFalse();
        assertThat(ping.getStatus()).isEqualTo(PingStatus.ACTIVE);

        ping.cancel(CREATED_AT.plus(Duration.ofMinutes(5)));
        assertThat(ping.effectiveStatus(EXPIRES_AT.plus(Duration.ofHours(5))))
                .isEqualTo(PingEffectiveStatus.CANCELLED);
        assertThat(ping.isEffectivelyActive(CREATED_AT.plus(Duration.ofMinutes(6)))).isFalse();
    }

    @Test
    void editDetails_updatesNoOpsAndRejectsInvalidStatesAtomically() {
        Ping ping = createValidPing(
                "Edit Test",
                PingCategory.COFFEE,
                "Old Place",
                "Old Note",
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        );

        Instant editTime = CREATED_AT.plus(Duration.ofMinutes(10));
        boolean editedLocationOnly = ping.editDetails("  New Place ", "Old Note", editTime);
        assertThat(editedLocationOnly).isTrue();
        assertThat(ping.getLocationText()).isEqualTo("New Place");
        assertThat(ping.getNote()).isEqualTo("Old Note");
        assertThat(ping.getUpdatedAt()).isEqualTo(editTime);

        boolean noOp = ping.editDetails(" \u00A0 New Place ", "Old Note", editTime.plus(Duration.ofMinutes(1)));
        assertThat(noOp).isFalse();
        assertThat(ping.getUpdatedAt()).isEqualTo(editTime);

        Instant clearTime = editTime.plus(Duration.ofMinutes(2));
        boolean cleared = ping.editDetails(" \u2003 ", null, clearTime);
        assertThat(cleared).isTrue();
        assertThat(ping.getLocationText()).isNull();
        assertThat(ping.getNote()).isNull();
        assertThat(ping.getUpdatedAt()).isEqualTo(clearTime);

        assertThatThrownBy(() -> ping.editDetails("Modified", "x".repeat(201), clearTime.plus(Duration.ofMinutes(1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ping.getLocationText()).isNull();
        assertThat(ping.getNote()).isNull();
        assertThat(ping.getUpdatedAt()).isEqualTo(clearTime);

        assertThatThrownBy(() -> ping.editDetails("Earlier", "Change", clearTime.minusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ping.getLocationText()).isNull();
        assertThat(ping.getUpdatedAt()).isEqualTo(clearTime);

        assertThatThrownBy(() -> ping.editDetails(null, null, CREATED_AT.minusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ping.editDetails(null, null, EXPIRES_AT))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ping.editDetails("New", null, EXPIRES_AT.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class);

        ping.cancel(clearTime.plus(Duration.ofMinutes(1)));
        assertThatThrownBy(() -> ping.editDetails(null, null, clearTime.plus(Duration.ofMinutes(2))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cancel_handlesSuccessIdempotencyAndInvalidTransitionsAtomically() {
        Ping ping = createValidPing(
                "Cancel Test",
                PingCategory.MOVIES,
                null,
                null,
                PingAudienceType.SELECTED_FRIENDS,
                null,
                EXPIRES_AT,
                4
        );

        ping.editDetails("Cinema", null, CREATED_AT.plus(Duration.ofMinutes(5)));

        assertThatThrownBy(() -> ping.cancel(CREATED_AT.minusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ping.getStatus()).isEqualTo(PingStatus.ACTIVE);

        assertThatThrownBy(() -> ping.cancel(CREATED_AT.plus(Duration.ofMinutes(4))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ping.getStatus()).isEqualTo(PingStatus.ACTIVE);

        assertThatThrownBy(() -> ping.cancel(EXPIRES_AT))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ping.cancel(EXPIRES_AT.plusSeconds(1)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(ping.getStatus()).isEqualTo(PingStatus.ACTIVE);
        assertThat(ping.getCancelledAt()).isNull();

        Instant cancelTime = CREATED_AT.plus(Duration.ofMinutes(5));
        assertThat(ping.cancel(cancelTime)).isTrue();
        assertThat(ping.getStatus()).isEqualTo(PingStatus.CANCELLED);
        assertThat(ping.getCancelledAt()).isEqualTo(cancelTime);
        assertThat(ping.getUpdatedAt()).isEqualTo(cancelTime);
        assertThat(ping.getExpiresAt()).isEqualTo(EXPIRES_AT);

        assertThat(ping.cancel(EXPIRES_AT.plus(Duration.ofHours(3)))).isFalse();
        assertThat(ping.getCancelledAt()).isEqualTo(cancelTime);
        assertThat(ping.getUpdatedAt()).isEqualTo(cancelTime);

        Ping sameTimeCancel = createValidPing(
                "Equality Cancel",
                PingCategory.OTHER,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                EXPIRES_AT,
                null
        );
        assertThat(sameTimeCancel.cancel(CREATED_AT)).isTrue();
        assertThat(sameTimeCancel.getCancelledAt()).isEqualTo(CREATED_AT);
        assertThat(sameTimeCancel.getUpdatedAt()).isEqualTo(CREATED_AT);
    }
}
