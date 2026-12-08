package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PingRecipientTest {

    private static final UUID PING_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000301");

    private static final UUID RECIPIENT_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000302");

    private static final UUID FRIENDSHIP_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000303");

    private static final Instant CREATED_AT =
            Instant.parse("2026-05-01T10:15:30.123456Z");

    @Test
    void create_validArguments_pinsIdentifierGenerationAndTimestamp() {
        PingRecipient recipient = PingRecipient.create(
                PING_ID,
                RECIPIENT_ID,
                FRIENDSHIP_ID,
                CREATED_AT
        );

        assertThat(recipient.getId())
                .isEqualTo(new PingRecipientId(PING_ID, RECIPIENT_ID));
        assertThat(recipient.getId().getPingId()).isEqualTo(PING_ID);
        assertThat(recipient.getId().getRecipientId()).isEqualTo(RECIPIENT_ID);
        assertThat(recipient.getFriendshipId()).isEqualTo(FRIENDSHIP_ID);
        assertThat(recipient.getCreatedAt()).isEqualTo(CREATED_AT);
    }

    static Stream<Arguments> nullArguments() {
        return Stream.of(
                Arguments.of(null, RECIPIENT_ID, FRIENDSHIP_ID, CREATED_AT),
                Arguments.of(PING_ID, null, FRIENDSHIP_ID, CREATED_AT),
                Arguments.of(PING_ID, RECIPIENT_ID, null, CREATED_AT),
                Arguments.of(PING_ID, RECIPIENT_ID, FRIENDSHIP_ID, null)
        );
    }

    @ParameterizedTest
    @MethodSource("nullArguments")
    void create_nullArgument_rejects(
            UUID pingId,
            UUID recipientId,
            UUID friendshipId,
            Instant now
    ) {
        assertThatThrownBy(() -> PingRecipient.create(
                pingId,
                recipientId,
                friendshipId,
                now
        )).isInstanceOf(NullPointerException.class);
    }
}
