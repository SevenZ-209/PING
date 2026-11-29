package com.ping.backend.dto.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ValidatedRegistrationTest {

    @Test
    void toString_doesNotExposeSensitiveValue() {
        String secret = "sensitive-test-value-123";
        ValidatedRegistration value = new ValidatedRegistration("test@example.com", secret, "Test User");

        assertThat(value.toString())
                .doesNotContain(secret, "test@example.com")
                .isEqualTo("ValidatedRegistration[password=REDACTED]");
        assertThat(value.password()).isEqualTo(secret);
    }
}
