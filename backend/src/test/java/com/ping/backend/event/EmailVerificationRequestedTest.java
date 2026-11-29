package com.ping.backend.event;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EmailVerificationRequestedTest {

    @Test
    void toString_doesNotExposeSensitiveValue() {
        String secret = "sensitive-test-value-123";
        EmailVerificationRequested value = new EmailVerificationRequested("test@example.com", secret);

        assertThat(value.toString())
                .doesNotContain(secret, "test@example.com")
                .isEqualTo("EmailVerificationRequested[verificationToken=REDACTED]");
        assertThat(value.verificationToken()).isEqualTo(secret);
    }
}
