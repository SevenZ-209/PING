package com.ping.backend.exception;

import java.util.Objects;

public class UserDiscoveryException extends RuntimeException {

    private final UserDiscoveryFailureReason reason;

    public UserDiscoveryException(UserDiscoveryFailureReason reason) {
        super(message(reason));
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public UserDiscoveryFailureReason getReason() {
        return reason;
    }

    private static String message(UserDiscoveryFailureReason reason) {
        return "User discovery failed: "
                + Objects.requireNonNull(reason, "reason is required").name();
    }
}
