package com.ping.backend.exception;

import java.util.Objects;

public class PingException extends RuntimeException {

    private final PingFailureReason reason;

    public PingException(PingFailureReason reason) {
        super(message(reason));
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public PingException(PingFailureReason reason, Throwable cause) {
        super(message(reason), cause);
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public PingFailureReason getReason() {
        return reason;
    }

    private static String message(PingFailureReason reason) {
        return "Ping operation failed: "
                + Objects.requireNonNull(reason, "reason is required").name();
    }
}
