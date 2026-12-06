package com.ping.backend.exception;

import java.util.Objects;

public class SocialOnboardingException extends RuntimeException {

    private final SocialOnboardingFailureReason reason;

    public SocialOnboardingException(SocialOnboardingFailureReason reason) {
        super(message(reason));
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public SocialOnboardingException(
            SocialOnboardingFailureReason reason,
            Throwable cause
    ) {
        super(message(reason), cause);
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public SocialOnboardingFailureReason getReason() {
        return reason;
    }

    private static String message(SocialOnboardingFailureReason reason) {
        return "Social onboarding failed: "
                + Objects.requireNonNull(reason, "reason is required").name();
    }
}
