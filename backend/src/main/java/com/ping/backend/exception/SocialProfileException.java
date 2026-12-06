package com.ping.backend.exception;

import java.util.Objects;

public class SocialProfileException extends RuntimeException {

    private final SocialProfileFailureReason reason;

    public SocialProfileException(SocialProfileFailureReason reason) {
        super(message(reason));
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public SocialProfileException(
            SocialProfileFailureReason reason,
            Throwable cause
    ) {
        super(message(reason), cause);
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public SocialProfileFailureReason getReason() {
        return reason;
    }

    private static String message(SocialProfileFailureReason reason) {
        return "Social profile operation failed: "
                + Objects.requireNonNull(reason, "reason is required").name();
    }
}
