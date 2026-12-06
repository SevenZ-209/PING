package com.ping.backend.validation;

import com.ping.backend.exception.UserSearchInputException;
import com.ping.backend.exception.UserSearchInputFailureReason;
import com.ping.backend.repository.UserSearchCriteria;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserSearchInputNormalizerTest {

    private UserSearchInputNormalizer normalizer;

    @BeforeEach
    void setUp() {
        normalizer = new UserSearchInputNormalizer();
    }

    @Test
    void ordinaryQuery_stripsBoundaryAndPreservesInternalWhitespace() {
        UserSearchCriteria criteria = normalizer.normalize(
                "  Minh   Anh  "
        );

        assertThat(criteria.mode())
                .isEqualTo(UserSearchCriteria.Mode.ORDINARY);
        assertThat(criteria.canonicalUsername()).isNull();
        assertThat(criteria.displayNameTerm())
                .isEqualTo("Minh   Anh");
    }

    @ParameterizedTest
    @NullSource
    void nullQuery_isRejected(String query) {
        assertThatThrownBy(() -> normalizer.normalize(query))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("rawQuery is required");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\u2003", "a", "@", "@a"})
    void blankAndShortEffectiveTerms_returnEmpty(String query) {
        assertThat(normalizer.normalize(query))
                .isEqualTo(UserSearchCriteria.empty());
    }

    @Test
    void unicodeCodePointBoundary_isAppliedAfterStrip() {
        String maximum = "🚀".repeat(100);

        UserSearchCriteria accepted = normalizer.normalize(
                "  " + maximum + "  "
        );
        assertThat(accepted.mode())
                .isEqualTo(UserSearchCriteria.Mode.ORDINARY);

        assertReason(
                () -> normalizer.normalize("🚀".repeat(101)),
                UserSearchInputFailureReason.QUERY_TOO_LONG
        );
    }

    @Test
    void ordinaryValidUsername_providesCanonicalAndDisplayBranches() {
        UserSearchCriteria criteria = normalizer.normalize("Minh.Anh");

        assertThat(criteria).isEqualTo(UserSearchCriteria.ordinary(
                "minh.anh",
                "Minh.Anh"
        ));
    }

    @Test
    void ordinaryInvalidUsernameSyntax_retainsDisplayBranch() {
        UserSearchCriteria spaces = normalizer.normalize("Minh Anh");
        UserSearchCriteria unicode = normalizer.normalize("Mình");
        UserSearchCriteria shortUsername = normalizer.normalize("ab");

        assertThat(spaces.canonicalUsername()).isNull();
        assertThat(unicode.canonicalUsername()).isNull();
        assertThat(shortUsername.canonicalUsername()).isNull();
        assertThat(spaces.displayNameTerm()).isEqualTo("Minh Anh");
    }

    @Test
    void usernameOnly_validInput_isCanonicalized() {
        assertThat(normalizer.normalize("  @MinhAnh  "))
                .isEqualTo(UserSearchCriteria.usernameOnly("minhanh"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "@ab",
            "@minh anh",
            "@mình",
            "@minh%anh",
            "@minh\\anh",
            "@minh__anh"
    })
    void usernameOnly_invalidFormat_isRejected(String query) {
        assertReason(
                () -> normalizer.normalize(query),
                UserSearchInputFailureReason.INVALID_USERNAME_SEARCH
        );
    }

    @Test
    void usernameValidationOccursBeforeLowercase() {
        assertReason(
                () -> normalizer.normalize("@Kelvin"),
                UserSearchInputFailureReason.INVALID_USERNAME_SEARCH
        );
    }

    @Test
    void displayTerm_preservesCharactersForDatabaseNormalization() {
        UserSearchCriteria criteria = normalizer.normalize("A\\B%_C");

        assertThat(criteria.canonicalUsername()).isNull();
        assertThat(criteria.displayNameTerm()).isEqualTo("A\\B%_C");
    }

    @Test
    void reservedUsername_isSearchable() {
        assertThat(normalizer.normalize("@ADMIN"))
                .isEqualTo(UserSearchCriteria.usernameOnly("admin"));
    }

    private void assertReason(
            ThrowingCall operation,
            UserSearchInputFailureReason reason
    ) {
        assertThatThrownBy(operation::invoke)
                .isInstanceOfSatisfying(
                        UserSearchInputException.class,
                        failure -> assertThat(failure.getReason())
                                .isEqualTo(reason)
                );
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
