package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PingParticipantTest {

    private static final UUID PARTICIPANT_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000401");

    private static final UUID PING_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000402");

    private static final UUID USER_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000403");

    private static final UUID FRIENDSHIP_F1 =
            UUID.fromString("00000000-0000-0000-0000-000000000404");

    private static final UUID FRIENDSHIP_F2 =
            UUID.fromString("00000000-0000-0000-0000-000000000405");

    private static final Instant JOINED_AT =
            Instant.parse("2026-05-01T10:15:30.123456Z");

    @Test
    void join_validArguments_setsInitialJoinedState() {
        PingParticipant participant = PingParticipant.join(
                PARTICIPANT_ID,
                PING_ID,
                USER_ID,
                FRIENDSHIP_F1,
                JOINED_AT
        );

        assertThat(participant.getId()).isEqualTo(PARTICIPANT_ID);
        assertThat(participant.getPingId()).isEqualTo(PING_ID);
        assertThat(participant.getUserId()).isEqualTo(USER_ID);
        assertThat(participant.getFriendshipId()).isEqualTo(FRIENDSHIP_F1);
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(participant.getJoinedAt()).isEqualTo(JOINED_AT);
        assertThat(participant.getLeftAt()).isNull();
        assertThat(participant.getUpdatedAt()).isEqualTo(JOINED_AT);
    }

    static Stream<Arguments> nullJoinArguments() {
        return Stream.of(
                Arguments.of(null, PING_ID, USER_ID, FRIENDSHIP_F1, JOINED_AT),
                Arguments.of(PARTICIPANT_ID, null, USER_ID, FRIENDSHIP_F1, JOINED_AT),
                Arguments.of(PARTICIPANT_ID, PING_ID, null, FRIENDSHIP_F1, JOINED_AT),
                Arguments.of(PARTICIPANT_ID, PING_ID, USER_ID, null, JOINED_AT),
                Arguments.of(PARTICIPANT_ID, PING_ID, USER_ID, FRIENDSHIP_F1, null)
        );
    }

    @ParameterizedTest
    @MethodSource("nullJoinArguments")
    void join_nullArgument_rejects(
            UUID id,
            UUID pingId,
            UUID userId,
            UUID friendshipId,
            Instant now
    ) {
        assertThatThrownBy(() -> PingParticipant.join(
                id,
                pingId,
                userId,
                friendshipId,
                now
        )).isInstanceOf(NullPointerException.class);
    }

    @Test
    void leave_handlesTransitionIdempotencyAndTimestampRegressionAtomically() {
        PingParticipant participant = PingParticipant.join(
                PARTICIPANT_ID,
                PING_ID,
                USER_ID,
                FRIENDSHIP_F1,
                JOINED_AT
        );

        assertThatThrownBy(() -> participant.leave(null))
                .isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() -> participant.leave(JOINED_AT.minusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(participant.getLeftAt()).isNull();

        Instant leftAt = JOINED_AT.plus(Duration.ofMinutes(5));
        assertThat(participant.leave(leftAt)).isTrue();
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.LEFT);
        assertThat(participant.getLeftAt()).isEqualTo(leftAt);
        assertThat(participant.getUpdatedAt()).isEqualTo(leftAt);
        assertThat(participant.getFriendshipId()).isEqualTo(FRIENDSHIP_F1);

        assertThat(participant.leave(leftAt.plus(Duration.ofMinutes(3)))).isFalse();
        assertThat(participant.getLeftAt()).isEqualTo(leftAt);
        assertThat(participant.getUpdatedAt()).isEqualTo(leftAt);
        assertThat(participant.getFriendshipId()).isEqualTo(FRIENDSHIP_F1);
    }

    @Test
    void rejoin_supportsAuthorizedLeftAndGenerationChangeWhileRejectingInvalidTransitions() {
        PingParticipant participant = PingParticipant.join(
                PARTICIPANT_ID,
                PING_ID,
                USER_ID,
                FRIENDSHIP_F1,
                JOINED_AT
        );

        assertThatThrownBy(() -> participant.rejoin(FRIENDSHIP_F1, JOINED_AT.plus(Duration.ofMinutes(1))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(participant.getUpdatedAt()).isEqualTo(JOINED_AT);

        Instant rejoinAfterRevocation = JOINED_AT.plus(Duration.ofMinutes(2));
        participant.rejoin(FRIENDSHIP_F2, rejoinAfterRevocation);
        assertThat(participant.getId()).isEqualTo(PARTICIPANT_ID);
        assertThat(participant.getPingId()).isEqualTo(PING_ID);
        assertThat(participant.getUserId()).isEqualTo(USER_ID);
        assertThat(participant.getFriendshipId()).isEqualTo(FRIENDSHIP_F2);
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(participant.getJoinedAt()).isEqualTo(rejoinAfterRevocation);
        assertThat(participant.getLeftAt()).isNull();
        assertThat(participant.getUpdatedAt()).isEqualTo(rejoinAfterRevocation);

        Instant leftAt = rejoinAfterRevocation.plus(Duration.ofMinutes(3));
        participant.leave(leftAt);

        assertThatThrownBy(() -> participant.rejoin(null, leftAt.plus(Duration.ofMinutes(1))))
                .isInstanceOf(NullPointerException.class);
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.LEFT);

        assertThatThrownBy(() -> participant.rejoin(FRIENDSHIP_F2, leftAt.minusSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.LEFT);
        assertThat(participant.getLeftAt()).isEqualTo(leftAt);
        assertThat(participant.getUpdatedAt()).isEqualTo(leftAt);

        Instant rejoinSameGen = leftAt.plus(Duration.ofMinutes(2));
        participant.rejoin(FRIENDSHIP_F2, rejoinSameGen);
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(participant.getFriendshipId()).isEqualTo(FRIENDSHIP_F2);
        assertThat(participant.getJoinedAt()).isEqualTo(rejoinSameGen);
        assertThat(participant.getLeftAt()).isNull();
        assertThat(participant.getUpdatedAt()).isEqualTo(rejoinSameGen);

        Instant leftAgain = rejoinSameGen.plus(Duration.ofMinutes(2));
        participant.leave(leftAgain);
        Instant rejoinNewGen = leftAgain.plus(Duration.ofMinutes(2));
        participant.rejoin(FRIENDSHIP_F1, rejoinNewGen);
        assertThat(participant.getFriendshipId()).isEqualTo(FRIENDSHIP_F1);
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
    }
}
