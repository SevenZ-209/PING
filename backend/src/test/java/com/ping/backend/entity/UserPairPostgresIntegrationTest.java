package com.ping.backend.entity;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class UserPairPostgresIntegrationTest {

    private static final int RANDOM_PAIR_COUNT = 64;
    private static final long RANDOM_SEED = 0x50494E4750414952L;

    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:17");

    @BeforeAll
    static void startPostgres() {
        POSTGRES.start();
    }

    @AfterAll
    static void stopPostgres() {
        POSTGRES.stop();
    }

    static Stream<Arguments> boundaryPairs() {
        return Stream.of(
                Arguments.of(
                        UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff"),
                        UUID.fromString("80000000-0000-0000-0000-000000000000")
                ),
                Arguments.of(
                        UUID.fromString("12345678-1234-5678-7fff-ffffffffffff"),
                        UUID.fromString("12345678-1234-5678-8000-000000000000")
                ),
                Arguments.of(
                        new UUID(0L, 0L),
                        new UUID(-1L, -1L)
                ),
                Arguments.of(
                        UUID.fromString("00000000-0000-0001-ffff-ffffffffffff"),
                        UUID.fromString("00000000-0000-0002-0000-000000000000")
                )
        );
    }

    @ParameterizedTest
    @MethodSource("boundaryPairs")
    void ordering_boundaryPair_matchesPostgres(UUID first, UUID second)
            throws SQLException {
        try (Connection connection = openConnection()) {
            assertMatchesPostgres(connection, first, second);
            assertMatchesPostgres(connection, second, first);
        }
    }

    @Test
    void ordering_deterministicRandomPairs_matchesPostgres()
            throws SQLException {
        Random random = new Random(RANDOM_SEED);

        try (Connection connection = openConnection()) {
            for (int index = 0; index < RANDOM_PAIR_COUNT; index++) {
                UUID first = new UUID(random.nextLong(), random.nextLong());
                UUID second = new UUID(random.nextLong(), random.nextLong());

                assertMatchesPostgres(connection, first, second);
                assertMatchesPostgres(connection, second, first);
            }
        }
    }

    private static Connection openConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword()
        );
    }

    private static void assertMatchesPostgres(
            Connection connection,
            UUID first,
            UUID second
    )
            throws SQLException {
        UserPair pair = UserPair.of(first, second);

        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT LEAST(?::uuid, ?::uuid),
                       GREATEST(?::uuid, ?::uuid)
                """)) {
            statement.setString(1, first.toString());
            statement.setString(2, second.toString());
            statement.setString(3, first.toString());
            statement.setString(4, second.toString());

            try (ResultSet result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                assertThat(pair.lowId())
                        .isEqualTo(result.getObject(1, UUID.class));
                assertThat(pair.highId())
                        .isEqualTo(result.getObject(2, UUID.class));
                assertThat(result.next()).isFalse();
            }
        }
    }
}
