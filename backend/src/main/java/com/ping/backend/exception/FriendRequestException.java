package com.ping.backend.exception;

import java.util.Objects;

public class FriendRequestException extends RuntimeException {

    private final FriendRequestFailureReason reason;

    public FriendRequestException(FriendRequestFailureReason reason) {
        super(message(reason));
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public FriendRequestException(
            FriendRequestFailureReason reason,
            Throwable cause
    ) {
        super(message(reason), cause);
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public FriendRequestFailureReason getReason() {
        return reason;
    }

    private static String message(FriendRequestFailureReason reason) {
        return "Friend request failed: "
                + Objects.requireNonNull(reason, "reason is required").name();
    }
}
