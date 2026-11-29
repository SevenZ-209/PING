package com.ping.backend.dto.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LoginRequestTest {

    @Test
    void toString_doesNotExposeSensitiveValue() {
        String secret = "sensitive-test-value-123";
        LoginRequest value = new LoginRequest("test@example.com", secret);

        assertThat(value.toString())
                .doesNotContain(secret, "test@example.com")
                .isEqualTo("LoginRequest[password=REDACTED]");
        assertThat(value.password()).isEqualTo(secret);
    }
}
