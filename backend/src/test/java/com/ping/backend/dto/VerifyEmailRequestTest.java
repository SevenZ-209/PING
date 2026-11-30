package com.ping.backend.dto;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class VerifyEmailRequestTest {

    @Test
    void toString_doesNotExposeVerificationToken() {
        String token = "sensitive-verification-token";
        VerifyEmailRequest request = new VerifyEmailRequest(token);

        assertThat(request.toString())
                .isEqualTo("VerifyEmailRequest[token=REDACTED]")
                .doesNotContain(token);
        assertThat(request.token()).isEqualTo(token);
    }
}
