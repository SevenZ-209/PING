package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FriendshipTest {

    private static final UUID FRIENDSHIP_ID =
            UUID.fromString("10000000-0000-0000-0000-000000000001");

    private static final UUID LOW_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final UUID HIGH_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final UUID THIRD_PARTY_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000003");

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    private static final Instant ENDED_AT =
            Instant.parse("2026-01-01T00:01:00.123456Z");

    @Test
    void create_validData_createsActiveFriendship() {
        Friendship friendship = createFriendship();

        assertThat(friendship.getId()).isEqualTo(FRIENDSHIP_ID);
        assertThat(friendship.getUserLowId()).isEqualTo(LOW_ID);
        assertThat(friendship.getUserHighId()).isEqualTo(HIGH_ID);
        assertThat(friendship.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(friendship.isActive()).isTrue();
        assertThat(friendship.getEndedAt()).isNull();
        assertThat(friendship.getEndedBy()).isNull();
        assertThat(friendship.getEndReason()).isNull();
    }

    @Test
    void create_reversedParticipants_canonicalizesToSamePair() {
        Friendship forward = createFriendship();
        Friendship reversed = Friendship.create(
                UUID.fromString("10000000-0000-0000-0000-000000000002"),
                HIGH_ID,
                LOW_ID,
                CREATED_AT
        );

        assertThat(reversed.getUserLowId())
                .isEqualTo(forward.getUserLowId());
        assertThat(reversed.getUserHighId())
                .isEqualTo(forward.getUserHighId());
    }

    @Test
    void create_highBitParticipants_usesUserPairUnsignedOrdering() {
        UUID belowSignedBoundary =
                UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff");
        UUID aboveSignedBoundary =
                UUID.fromString("80000000-0000-0000-0000-000000000000");

        Friendship friendship = Friendship.create(
                FRIENDSHIP_ID,
                aboveSignedBoundary,
                belowSignedBoundary,
                CREATED_AT
        );

        assertThat(friendship.getUserLowId()).isEqualTo(belowSignedBoundary);
        assertThat(friendship.getUserHighId()).isEqualTo(aboveSignedBoundary);
    }

    static Stream<Arguments> requiredCreationArguments() {
        return Stream.of(
                Arguments.of(null, LOW_ID, HIGH_ID, CREATED_AT, "id"),
                Arguments.of(
                        FRIENDSHIP_ID,
                        null,
                        HIGH_ID,
                        CREATED_AT,
                        "firstUserId"
                ),
                Arguments.of(
                        FRIENDSHIP_ID,
                        LOW_ID,
                        null,
                        CREATED_AT,
                        "secondUserId"
                ),
                Arguments.of(
                        FRIENDSHIP_ID,
                        LOW_ID,
                        HIGH_ID,
                        null,
                        "now"
                )
        );
    }

    @ParameterizedTest(name = "null {4}")
    @MethodSource("requiredCreationArguments")
    void create_nullRequiredArgument_rejects(
            UUID id,
            UUID firstUserId,
            UUID secondUserId,
            Instant now,
            String argumentName
    ) {
        assertThatThrownBy(() -> Friendship.create(
                id,
                firstUserId,
                secondUserId,
                now
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage(argumentName + " is required");
    }

    @Test
    void create_selfPair_rejects() {
        assertThatThrownBy(() -> Friendship.create(
                FRIENDSHIP_ID,
                LOW_ID,
                LOW_ID,
                CREATED_AT
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("User pair must contain distinct IDs");
    }

    static Stream<Arguments> validEndings() {
        return Stream.of(
                Arguments.of(LOW_ID, FriendshipEndReason.UNFRIENDED),
                Arguments.of(HIGH_ID, FriendshipEndReason.UNFRIENDED),
                Arguments.of(LOW_ID, FriendshipEndReason.BLOCKED),
                Arguments.of(HIGH_ID, FriendshipEndReason.BLOCKED)
        );
    }

    @ParameterizedTest
    @MethodSource("validEndings")
    void end_validReasonAndParticipant_recordsHistoricalMetadata(
            UUID endedBy,
            FriendshipEndReason reason
    ) {
        Friendship friendship = createFriendship();

        friendship.end(endedBy, reason, ENDED_AT);

        assertThat(friendship.isActive()).isFalse();
        assertThat(friendship.getEndedAt()).isEqualTo(ENDED_AT);
        assertThat(friendship.getEndedBy()).isEqualTo(endedBy);
        assertThat(friendship.getEndReason()).isEqualTo(reason);
        assertImmutableFields(friendship, FRIENDSHIP_ID, CREATED_AT);
    }

    @ParameterizedTest
    @EnumSource(FriendshipEndReason.class)
    void end_atCreationTimestamp_accepts(FriendshipEndReason reason) {
        Friendship friendship = createFriendship();

        friendship.end(LOW_ID, reason, CREATED_AT);

        assertThat(friendship.getEndedAt()).isEqualTo(CREATED_AT);
        assertThat(friendship.isActive()).isFalse();
    }

    static Stream<Arguments> invalidEndArguments() {
        return Stream.of(
                Arguments.of(
                        null,
                        FriendshipEndReason.UNFRIENDED,
                        ENDED_AT,
                        NullPointerException.class,
                        "endedBy is required"
                ),
                Arguments.of(
                        LOW_ID,
                        null,
                        ENDED_AT,
                        NullPointerException.class,
                        "reason is required"
                ),
                Arguments.of(
                        LOW_ID,
                        FriendshipEndReason.UNFRIENDED,
                        null,
                        NullPointerException.class,
                        "now is required"
                ),
                Arguments.of(
                        THIRD_PARTY_ID,
                        FriendshipEndReason.UNFRIENDED,
                        ENDED_AT,
                        IllegalArgumentException.class,
                        "endedBy must belong to the friendship"
                ),
                Arguments.of(
                        LOW_ID,
                        FriendshipEndReason.UNFRIENDED,
                        CREATED_AT.minusNanos(1),
                        IllegalArgumentException.class,
                        "endedAt must not be before createdAt"
                )
        );
    }

    @ParameterizedTest
    @MethodSource("invalidEndArguments")
    void end_invalidArgument_rejectsAndPreservesActiveState(
            UUID endedBy,
            FriendshipEndReason reason,
            Instant now,
            Class<? extends Throwable> exceptionType,
            String message
    ) {
        Friendship friendship = createFriendship();

        assertThatThrownBy(() -> friendship.end(endedBy, reason, now))
                .isInstanceOf(exceptionType)
                .hasMessage(message);

        assertActiveState(friendship);
    }

    static Stream<Arguments> repeatedEndings() {
        return Stream.of(
                Arguments.of(LOW_ID, FriendshipEndReason.UNFRIENDED),
                Arguments.of(LOW_ID, FriendshipEndReason.BLOCKED),
                Arguments.of(HIGH_ID, FriendshipEndReason.UNFRIENDED)
        );
    }

    @ParameterizedTest
    @MethodSource("repeatedEndings")
    void end_alreadyEnded_rejectsAndPreservesOriginalHistory(
            UUID repeatedEndedBy,
            FriendshipEndReason repeatedReason
    ) {
        Friendship friendship = createFriendship();
        friendship.end(LOW_ID, FriendshipEndReason.UNFRIENDED, ENDED_AT);

        assertThatThrownBy(() -> friendship.end(
                repeatedEndedBy,
                repeatedReason,
                ENDED_AT.plusSeconds(1)
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Friendship is already ended");

        assertThat(friendship.getEndedAt()).isEqualTo(ENDED_AT);
        assertThat(friendship.getEndedBy()).isEqualTo(LOW_ID);
        assertThat(friendship.getEndReason())
                .isEqualTo(FriendshipEndReason.UNFRIENDED);
        assertImmutableFields(friendship, FRIENDSHIP_ID, CREATED_AT);
    }

    @Test
    void create_afterEndedLifecycle_representsRefriendingWithNewIdentity() {
        Friendship previous = createFriendship();
        previous.end(LOW_ID, FriendshipEndReason.UNFRIENDED, ENDED_AT);
        UUID newFriendshipId =
                UUID.fromString("10000000-0000-0000-0000-000000000002");
        Instant refriendedAt = ENDED_AT.plusSeconds(1);

        Friendship refriended = Friendship.create(
                newFriendshipId,
                HIGH_ID,
                LOW_ID,
                refriendedAt
        );

        assertThat(refriended.getId()).isEqualTo(newFriendshipId);
        assertThat(refriended.getUserLowId()).isEqualTo(LOW_ID);
        assertThat(refriended.getUserHighId()).isEqualTo(HIGH_ID);
        assertThat(refriended.getCreatedAt()).isEqualTo(refriendedAt);
        assertThat(refriended.isActive()).isTrue();
        assertThat(previous.isActive()).isFalse();
        assertThat(previous.getEndedAt()).isEqualTo(ENDED_AT);
        assertThat(previous.getEndedBy()).isEqualTo(LOW_ID);
        assertThat(previous.getEndReason())
                .isEqualTo(FriendshipEndReason.UNFRIENDED);
    }

    private static Friendship createFriendship() {
        return Friendship.create(
                FRIENDSHIP_ID,
                LOW_ID,
                HIGH_ID,
                CREATED_AT
        );
    }

    private static void assertActiveState(Friendship friendship) {
        assertThat(friendship.isActive()).isTrue();
        assertThat(friendship.getEndedAt()).isNull();
        assertThat(friendship.getEndedBy()).isNull();
        assertThat(friendship.getEndReason()).isNull();
        assertImmutableFields(friendship, FRIENDSHIP_ID, CREATED_AT);
    }

    private static void assertImmutableFields(
            Friendship friendship,
            UUID expectedId,
            Instant expectedCreatedAt
    ) {
        assertThat(friendship.getId()).isEqualTo(expectedId);
        assertThat(friendship.getUserLowId()).isEqualTo(LOW_ID);
        assertThat(friendship.getUserHighId()).isEqualTo(HIGH_ID);
        assertThat(friendship.getCreatedAt()).isEqualTo(expectedCreatedAt);
    }
}
