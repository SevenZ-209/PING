package com.ping.backend.exception;

import java.util.Objects;

public class UserSearchInputException extends RuntimeException {

    private final UserSearchInputFailureReason reason;

    public UserSearchInputException(UserSearchInputFailureReason reason) {
        super(message(reason));
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public UserSearchInputException(
            UserSearchInputFailureReason reason,
            Throwable cause
    ) {
        super(message(reason), cause);
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public UserSearchInputFailureReason getReason() {
        return reason;
    }

    private static String message(UserSearchInputFailureReason reason) {
        return "User search input failed: "
                + Objects.requireNonNull(reason, "reason is required").name();
    }
}
