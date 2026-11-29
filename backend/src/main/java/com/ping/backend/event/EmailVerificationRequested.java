package com.ping.backend.event;

public record EmailVerificationRequested(
        String recipientEmail,
        String verificationToken
) {

    @Override
    public String toString() {
        return "EmailVerificationRequested[verificationToken=REDACTED]";
    }
}
