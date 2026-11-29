package com.ping.backend.dto.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ValidatedLoginTest {

    @Test
    void toString_doesNotExposeSensitiveValue() {
        String secret = "sensitive-test-value-123";
        ValidatedLogin value = new ValidatedLogin("test@example.com", secret);

        assertThat(value.toString())
                .doesNotContain(secret, "test@example.com")
                .isEqualTo("ValidatedLogin[password=REDACTED]");
        assertThat(value.password()).isEqualTo(secret);
    }
}
