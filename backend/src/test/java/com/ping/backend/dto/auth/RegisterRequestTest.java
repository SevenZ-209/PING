package com.ping.backend.dto.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RegisterRequestTest {

    @Test
    void toString_doesNotExposeSensitiveValue() {
        String secret = "sensitive-test-value-123";
        RegisterRequest value = new RegisterRequest("test@example.com", secret, "Test User");

        assertThat(value.toString())
                .doesNotContain(secret, "test@example.com")
                .isEqualTo("RegisterRequest[password=REDACTED]");
        assertThat(value.password()).isEqualTo(secret);
    }
}
