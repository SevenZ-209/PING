package com.ping.backend.entity;

import java.util.Objects;
import java.util.UUID;

public record UserPair(UUID lowId, UUID highId) {

    public UserPair {
        lowId = Objects.requireNonNull(lowId, "lowId is required");
        highId = Objects.requireNonNull(highId, "highId is required");

        if (lowId.equals(highId)) {
            throw new IllegalArgumentException("User pair must contain distinct IDs");
        }

        if (compareUnsigned(lowId, highId) > 0) {
            UUID originalLowId = lowId;
            lowId = highId;
            highId = originalLowId;
        }
    }

    public static UserPair of(UUID first, UUID second) {
        Objects.requireNonNull(first, "first is required");
        Objects.requireNonNull(second, "second is required");
        return new UserPair(first, second);
    }

    private static int compareUnsigned(UUID first, UUID second) {
        int mostSignificantComparison = Long.compareUnsigned(
                first.getMostSignificantBits(),
                second.getMostSignificantBits()
        );

        if (mostSignificantComparison != 0) {
            return mostSignificantComparison;
        }

        return Long.compareUnsigned(
                first.getLeastSignificantBits(),
                second.getLeastSignificantBits()
        );
    }
}
