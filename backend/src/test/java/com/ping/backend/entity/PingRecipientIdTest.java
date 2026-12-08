package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PingRecipientIdTest {

    private static final UUID PING_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000201");

    private static final UUID RECIPIENT_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000202");

    private static final UUID OTHER_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000203");

    @Test
    void constructor_validComponents_preservesValues() {
        PingRecipientId id = new PingRecipientId(PING_ID, RECIPIENT_ID);

        assertThat(id.getPingId()).isEqualTo(PING_ID);
        assertThat(id.getRecipientId()).isEqualTo(RECIPIENT_ID);
    }

    static Stream<Arguments> nullComponents() {
        return Stream.of(
                Arguments.of(null, RECIPIENT_ID, "pingId is required"),
                Arguments.of(PING_ID, null, "recipientId is required")
        );
    }

    @ParameterizedTest
    @MethodSource("nullComponents")
    void constructor_nullComponent_rejects(
            UUID pingId,
            UUID recipientId,
            String message
    ) {
        assertThatThrownBy(() -> new PingRecipientId(pingId, recipientId))
                .isInstanceOf(NullPointerException.class)
                .hasMessage(message);
    }

    @Test
    void sameComponents_produceEqualIdsAndHashCodes() {
        PingRecipientId first = new PingRecipientId(PING_ID, RECIPIENT_ID);
        PingRecipientId second = new PingRecipientId(PING_ID, RECIPIENT_ID);

        assertThat(first).isEqualTo(second);
        assertThat(first.hashCode()).isEqualTo(second.hashCode());
    }

    @Test
    void differentPingOrRecipientIds_areNotEqual() {
        PingRecipientId base = new PingRecipientId(PING_ID, RECIPIENT_ID);

        assertThat(base).isNotEqualTo(new PingRecipientId(OTHER_ID, RECIPIENT_ID));
        assertThat(base).isNotEqualTo(new PingRecipientId(PING_ID, OTHER_ID));
        assertThat(base).isNotEqualTo(null);
        assertThat(base).isNotEqualTo("other");
    }

    @Test
    void serialization_roundTripsWithValueEquality() throws Exception {
        PingRecipientId original = new PingRecipientId(PING_ID, RECIPIENT_ID);
        byte[] bytes;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ObjectOutputStream objectOut = new ObjectOutputStream(out)) {
            objectOut.writeObject(original);
            bytes = out.toByteArray();
        }

        PingRecipientId restored;
        try (ObjectInputStream objectIn =
                     new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            restored = (PingRecipientId) objectIn.readObject();
        }

        assertThat(restored).isEqualTo(original);
        assertThat(restored.hashCode()).isEqualTo(original.hashCode());
    }
}
