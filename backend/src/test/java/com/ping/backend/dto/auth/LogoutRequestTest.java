
package com.ping.backend.dto.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LogoutRequestTest {

    @Test
    void toString_doesNotExposeRefreshToken() {
        String rawToken = "A".repeat(43);

        LogoutRequest request = new LogoutRequest(rawToken);

        assertThat(request.toString())
                .doesNotContain(rawToken)
                .isEqualTo("LogoutRequest[refreshToken=REDACTED]");
    }
}
