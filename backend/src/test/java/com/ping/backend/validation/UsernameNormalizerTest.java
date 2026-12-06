package com.ping.backend.validation;

import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsernameNormalizerTest {

    private final UsernameNormalizer normalizer = new UsernameNormalizer();

    @Test
    void normalize_uppercaseAscii_returnsCanonicalLowercase() {
        assertThat(normalizer.normalize("PING.User_7"))
                .isEqualTo("ping.user_7");
    }

    @Test
    void normalize_boundaryWhitespace_stripsOnlyBoundaries() {
        assertThat(normalizer.normalize(" \t Ping.User \n"))
                .isEqualTo("ping.user");
    }

    @Test
    void normalize_usesLocaleRoot() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertThat(normalizer.normalize("IUSER"))
                    .isEqualTo("iuser");
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void normalize_unicodeThatCouldLowercaseToAscii_rejectsBeforeLowercase() {
        assertInvalid("\u212Ahoa");
    }

    @Test
    void normalize_leadingAt_rejects() {
        assertInvalid("@pinguser");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "  ",
            "ab",
            "abcdefghijklmnopqrstuvwxyz",
            ".ping",
            "ping_",
            "ping..user",
            "ping._user",
            "ping user",
            "píng"
    })
    void normalize_invalidFormatOrLength_rejects(String value) {
        assertInvalid(value);
    }

    @Test
    void normalize_null_rejects() {
        assertInvalid(null);
    }

    @Test
    void normalize_validSeparators_preservesThem() {
        assertThat(normalizer.normalize("Ping.User_Name"))
                .isEqualTo("ping.user_name");
    }

    private void assertInvalid(String value) {
        assertThatThrownBy(() -> normalizer.normalize(value))
                .isInstanceOfSatisfying(
                        SocialOnboardingException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        SocialOnboardingFailureReason
                                                .INVALID_USERNAME
                                )
                );
    }
}
