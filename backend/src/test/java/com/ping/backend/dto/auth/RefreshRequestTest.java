
package com.ping.backend.dto.auth;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RefreshRequestTest {

    @Test
    void toString_doesNotExposeRawRefreshToken() {
        String rawToken = "A".repeat(43);

        RefreshRequest request = new RefreshRequest(rawToken);

        assertThat(request.toString())
                .doesNotContain(rawToken)
                .isEqualTo("RefreshRequest[refreshToken=REDACTED]");
    }
}
