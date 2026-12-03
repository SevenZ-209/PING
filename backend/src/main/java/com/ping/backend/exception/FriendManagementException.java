package com.ping.backend.exception;

import java.util.Objects;

public class FriendManagementException extends RuntimeException {

    private final FriendManagementFailureReason reason;

    public FriendManagementException(FriendManagementFailureReason reason) {
        super(message(reason));
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public FriendManagementException(
            FriendManagementFailureReason reason,
            Throwable cause
    ) {
        super(message(reason), cause);
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public FriendManagementFailureReason getReason() {
        return reason;
    }

    private static String message(FriendManagementFailureReason reason) {
        return "Friend management failed: "
                + Objects.requireNonNull(reason, "reason is required").name();
    }
}
