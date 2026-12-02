package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class RelationshipLockKeyGeneratorTest {

    private final RelationshipLockKeyGenerator generator =
            new RelationshipLockKeyGenerator();

    @Test
    void generate_matchesApprovedPositiveVector() {
        UserPair pair = UserPair.of(
                uuid("00000000-0000-0000-0000-000000000001"),
                uuid("00000000-0000-0000-0000-000000000002")
        );

        assertThat(generator.generate(pair))
                .isEqualTo(5438542025168280193L);
    }

    @Test
    void generate_matchesApprovedNegativeVector() {
        UserPair pair = UserPair.of(
                uuid("00000000-0000-0000-0000-000000000001"),
                uuid("00000000-0000-0000-0000-000000000006")
        );

        assertThat(generator.generate(pair))
                .isEqualTo(-7159349994386423738L);
    }

    @Test
    void generate_reversedInputsProduceSameKey() {
        UUID first = uuid("00000000-0000-0000-0000-000000000001");
        UUID second = uuid("00000000-0000-0000-0000-000000000006");

        assertThat(generator.generate(UserPair.of(first, second)))
                .isEqualTo(generator.generate(UserPair.of(second, first)));
    }

    @Test
    void generate_usesUnsignedCanonicalOrderingForHighBitUuids() {
        UUID lower = uuid("80000000-0000-0000-0000-000000000000");
        UUID higher = uuid("ffffffff-ffff-ffff-ffff-ffffffffffff");

        UserPair pair = UserPair.of(higher, lower);

        assertThat(pair.lowId()).isEqualTo(lower);
        assertThat(pair.highId()).isEqualTo(higher);
        assertThat(generator.generate(pair))
                .isEqualTo(2063609172291917232L);
    }

    @Test
    void generate_matchesVectorAcrossUuidMostSignificantBitBoundary() {
        UUID positiveHalf = uuid(
                "7fffffff-ffff-ffff-ffff-ffffffffffff"
        );
        UUID negativeHalf = uuid(
                "80000000-0000-0000-0000-000000000000"
        );

        assertThat(generator.generate(UserPair.of(
                negativeHalf,
                positiveHalf
        ))).isEqualTo(4694086075994940253L);
    }

    @Test
    void generate_preservesNetworkOrderAndSignedBigEndianConversion() {
        UserPair pair = UserPair.of(
                uuid("00000000-0000-0000-0000-000000000001"),
                uuid("00000000-0000-0000-0000-000000000003")
        );

        assertThat(generator.generate(pair))
                .isEqualTo(150248567815220123L);
    }

    @Test
    void generate_isDeterministicAcrossRepeatedCalls() {
        UserPair pair = UserPair.of(
                UUID.fromString("12345678-9abc-def0-8123-456789abcdef"),
                UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff")
        );

        long expected = generator.generate(pair);

        for (int iteration = 0; iteration < 100; iteration++) {
            assertThat(generator.generate(pair)).isEqualTo(expected);
        }
    }

    @Test
    void generate_representativeDistinctPairsProduceDistinctKeys() {
        UUID first = uuid("00000000-0000-0000-0000-000000000001");

        long firstKey = generator.generate(UserPair.of(
                first,
                uuid("00000000-0000-0000-0000-000000000002")
        ));
        long secondKey = generator.generate(UserPair.of(
                first,
                uuid("00000000-0000-0000-0000-000000000003")
        ));
        long thirdKey = generator.generate(UserPair.of(
                first,
                uuid("00000000-0000-0000-0000-000000000006")
        ));

        assertThat(firstKey).isNotEqualTo(secondKey);
        assertThat(firstKey).isNotEqualTo(thirdKey);
        assertThat(secondKey).isNotEqualTo(thirdKey);
    }

    @Test
    void generate_nullPairIsRejected() {
        assertThatNullPointerException()
                .isThrownBy(() -> generator.generate(null))
                .withMessage("pair is required");
    }

    private UUID uuid(String value) {
        return UUID.fromString(value);
    }
}
