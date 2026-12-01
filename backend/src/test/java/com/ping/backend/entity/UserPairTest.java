package com.ping.backend.entity;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserPairTest {

    private static final UUID LOW_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final UUID HIGH_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    @Test
    void of_alreadyOrderedInput_preservesOrder() {
        UserPair pair = UserPair.of(LOW_ID, HIGH_ID);

        assertThat(pair.lowId()).isEqualTo(LOW_ID);
        assertThat(pair.highId()).isEqualTo(HIGH_ID);
    }

    @Test
    void of_reversedInput_canonicalizesOrder() {
        UserPair pair = UserPair.of(HIGH_ID, LOW_ID);

        assertThat(pair.lowId()).isEqualTo(LOW_ID);
        assertThat(pair.highId()).isEqualTo(HIGH_ID);
    }

    @Test
    void constructor_reversedInput_canonicalizesOrder() {
        UserPair pair = new UserPair(HIGH_ID, LOW_ID);

        assertThat(pair.lowId()).isEqualTo(LOW_ID);
        assertThat(pair.highId()).isEqualTo(HIGH_ID);
    }

    @Test
    void factoryAndConstructor_sameInput_produceEqualPairs() {
        assertThat(UserPair.of(HIGH_ID, LOW_ID))
                .isEqualTo(new UserPair(HIGH_ID, LOW_ID));
    }

    @Test
    void of_reversedInputs_producesSymmetricEquality() {
        assertThat(UserPair.of(LOW_ID, HIGH_ID))
                .isEqualTo(UserPair.of(HIGH_ID, LOW_ID));
    }

    @Test
    void of_reversedInputs_producesConsistentHashCode() {
        assertThat(UserPair.of(LOW_ID, HIGH_ID).hashCode())
                .isEqualTo(UserPair.of(HIGH_ID, LOW_ID).hashCode());
    }

    @Test
    void differentPairs_areNotEqual() {
        UUID anotherId =
                UUID.fromString("00000000-0000-0000-0000-000000000003");

        assertThat(UserPair.of(LOW_ID, HIGH_ID))
                .isNotEqualTo(UserPair.of(LOW_ID, anotherId));
    }

    @Test
    void of_nullFirst_rejects() {
        assertThatThrownBy(() -> UserPair.of(null, HIGH_ID))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("first is required");
    }

    @Test
    void of_nullSecond_rejects() {
        assertThatThrownBy(() -> UserPair.of(LOW_ID, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("second is required");
    }

    @Test
    void constructor_nullLowId_rejects() {
        assertThatThrownBy(() -> new UserPair(null, HIGH_ID))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("lowId is required");
    }

    @Test
    void constructor_nullHighId_rejects() {
        assertThatThrownBy(() -> new UserPair(LOW_ID, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("highId is required");
    }

    @Test
    void selfPair_rejects() {
        assertThatThrownBy(() -> UserPair.of(LOW_ID, LOW_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("User pair must contain distinct IDs");
    }

    @Test
    void mostSignificantSignedBoundary_usesUnsignedOrder() {
        UUID belowSignedBoundary =
                UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff");
        UUID aboveSignedBoundary =
                UUID.fromString("80000000-0000-0000-0000-000000000000");

        UserPair pair = UserPair.of(aboveSignedBoundary, belowSignedBoundary);

        assertThat(pair.lowId()).isEqualTo(belowSignedBoundary);
        assertThat(pair.highId()).isEqualTo(aboveSignedBoundary);
    }

    @Test
    void leastSignificantSignedBoundary_usesUnsignedOrder() {
        UUID belowSignedBoundary =
                UUID.fromString("12345678-1234-5678-7fff-ffffffffffff");
        UUID aboveSignedBoundary =
                UUID.fromString("12345678-1234-5678-8000-000000000000");

        UserPair pair = UserPair.of(aboveSignedBoundary, belowSignedBoundary);

        assertThat(pair.lowId()).isEqualTo(belowSignedBoundary);
        assertThat(pair.highId()).isEqualTo(aboveSignedBoundary);
    }

    @Test
    void minimumAndMaximumUuid_canonicalizeToUnsignedBoundaries() {
        UUID minimum = new UUID(0L, 0L);
        UUID maximum = new UUID(-1L, -1L);

        UserPair pair = new UserPair(maximum, minimum);

        assertThat(pair.lowId()).isEqualTo(minimum);
        assertThat(pair.highId()).isEqualTo(maximum);
    }
}
