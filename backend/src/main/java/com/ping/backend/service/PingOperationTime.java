package com.ping.backend.service;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

@Component
public class PingOperationTime {

    private final Clock clock;

    public PingOperationTime(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    public Instant captureNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    public Instant normalizeTimestamp(Instant timestamp) {
        Objects.requireNonNull(timestamp, "timestamp is required");
        return timestamp.truncatedTo(ChronoUnit.MICROS);
    }
}
