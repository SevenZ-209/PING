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

class UserBlockIdTest {

    private static final UUID BLOCKER_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final UUID BLOCKED_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final UUID OTHER_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000003");

    @Test
    void constructor_validDirectionalIdentity_preservesOrder() {
        UserBlockId id = new UserBlockId(BLOCKER_ID, BLOCKED_ID);

        assertThat(id.getBlockerId()).isEqualTo(BLOCKER_ID);
        assertThat(id.getBlockedId()).isEqualTo(BLOCKED_ID);
    }

    static Stream<Arguments> nullParticipants() {
        return Stream.of(
                Arguments.of(null, BLOCKED_ID, "blockerId is required"),
                Arguments.of(BLOCKER_ID, null, "blockedId is required")
        );
    }

    @ParameterizedTest
    @MethodSource("nullParticipants")
    void constructor_nullParticipant_rejects(
            UUID blockerId,
            UUID blockedId,
            String message
    ) {
        assertThatThrownBy(() -> new UserBlockId(blockerId, blockedId))
                .isInstanceOf(NullPointerException.class)
                .hasMessage(message);
    }

    @Test
    void constructor_selfBlock_rejects() {
        assertThatThrownBy(() -> new UserBlockId(BLOCKER_ID, BLOCKER_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("blockerId and blockedId must be different");
    }

    @Test
    void sameOrderedPair_producesEqualIdsAndHashCodes() {
        UserBlockId first = new UserBlockId(BLOCKER_ID, BLOCKED_ID);
        UserBlockId second = new UserBlockId(BLOCKER_ID, BLOCKED_ID);

        assertThat(first).isEqualTo(second);
        assertThat(first.hashCode()).isEqualTo(second.hashCode());
    }

    @Test
    void reversedPair_isNotEqual() {
        UserBlockId forward = new UserBlockId(BLOCKER_ID, BLOCKED_ID);
        UserBlockId reversed = new UserBlockId(BLOCKED_ID, BLOCKER_ID);

        assertThat(forward).isNotEqualTo(reversed);
    }

    @Test
    void differentBlockerId_isNotEqual() {
        UserBlockId first = new UserBlockId(BLOCKER_ID, BLOCKED_ID);
        UserBlockId second = new UserBlockId(OTHER_ID, BLOCKED_ID);

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void differentBlockedId_isNotEqual() {
        UserBlockId first = new UserBlockId(BLOCKER_ID, BLOCKED_ID);
        UserBlockId second = new UserBlockId(BLOCKER_ID, OTHER_ID);

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void equality_nullAndUnrelatedType_returnsFalse() {
        UserBlockId id = new UserBlockId(BLOCKER_ID, BLOCKED_ID);

        assertThat(id).isNotEqualTo(null);
        assertThat(id).isNotEqualTo("not a user block ID");
    }

    @Test
    void serializationRoundTrip_preservesDirectionalIdentityAndEquality()
            throws Exception {
        UserBlockId original = new UserBlockId(BLOCKER_ID, BLOCKED_ID);
        byte[] serialized;

        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             ObjectOutputStream output = new ObjectOutputStream(bytes)) {
            output.writeObject(original);
            output.flush();
            serialized = bytes.toByteArray();
        }

        UserBlockId restored;
        try (ByteArrayInputStream bytes = new ByteArrayInputStream(serialized);
             ObjectInputStream input = new ObjectInputStream(bytes)) {
            restored = (UserBlockId) input.readObject();
        }

        assertThat(restored).isEqualTo(original);
        assertThat(restored.hashCode()).isEqualTo(original.hashCode());
        assertThat(restored.getBlockerId()).isEqualTo(BLOCKER_ID);
        assertThat(restored.getBlockedId()).isEqualTo(BLOCKED_ID);
    }
}
