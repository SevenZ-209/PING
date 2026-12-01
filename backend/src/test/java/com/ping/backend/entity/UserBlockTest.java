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

class UserBlockTest {

    private static final UUID BLOCKER_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final UUID BLOCKED_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    @Test
    void create_validData_preservesDirectionalIdentityAndTimestamp() {
        UserBlock block = UserBlock.create(
                BLOCKER_ID,
                BLOCKED_ID,
                CREATED_AT
        );

        assertThat(block.getId())
                .isEqualTo(new UserBlockId(BLOCKER_ID, BLOCKED_ID));
        assertThat(block.getId().getBlockerId()).isEqualTo(BLOCKER_ID);
        assertThat(block.getId().getBlockedId()).isEqualTo(BLOCKED_ID);
        assertThat(block.getCreatedAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void create_reversedParticipants_createsDistinctDirectionalIdentity() {
        UserBlock forward = UserBlock.create(
                BLOCKER_ID,
                BLOCKED_ID,
                CREATED_AT
        );
        UserBlock reversed = UserBlock.create(
                BLOCKED_ID,
                BLOCKER_ID,
                CREATED_AT
        );

        assertThat(forward.getId()).isNotEqualTo(reversed.getId());
        assertThat(reversed.getId().getBlockerId()).isEqualTo(BLOCKED_ID);
        assertThat(reversed.getId().getBlockedId()).isEqualTo(BLOCKER_ID);
    }

    static Stream<Arguments> nullArguments() {
        return Stream.of(
                Arguments.of(
                        null,
                        BLOCKED_ID,
                        CREATED_AT,
                        "blockerId is required"
                ),
                Arguments.of(
                        BLOCKER_ID,
                        null,
                        CREATED_AT,
                        "blockedId is required"
                ),
                Arguments.of(
                        BLOCKER_ID,
                        BLOCKED_ID,
                        null,
                        "now is required"
                )
        );
    }

    @ParameterizedTest
    @MethodSource("nullArguments")
    void create_nullRequiredArgument_rejects(
            UUID blockerId,
            UUID blockedId,
            Instant now,
            String message
    ) {
        assertThatThrownBy(() -> UserBlock.create(
                blockerId,
                blockedId,
                now
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage(message);
    }

    @Test
    void create_selfBlock_rejects() {
        assertThatThrownBy(() -> UserBlock.create(
                BLOCKER_ID,
                BLOCKER_ID,
                CREATED_AT
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("blockerId and blockedId must be different");
    }
}
