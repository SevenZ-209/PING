package com.ping.backend.validation;

import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.UserSearchInputException;
import com.ping.backend.exception.UserSearchInputFailureReason;
import com.ping.backend.repository.UserSearchCriteria;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

@Component
public class UserSearchInputNormalizer {

    private static final int MINIMUM_TERM_CODE_POINTS = 2;
    private static final int MAXIMUM_QUERY_CODE_POINTS = 100;
    private static final Pattern ASCII_USERNAME_INPUT =
            Pattern.compile("[A-Za-z0-9._]+");

    public UserSearchCriteria normalize(String rawQuery) {
        Objects.requireNonNull(rawQuery, "rawQuery is required");
        String query = rawQuery.strip();
        int queryLength = codePointLength(query);
        if (queryLength > MAXIMUM_QUERY_CODE_POINTS) {
            throw new UserSearchInputException(
                    UserSearchInputFailureReason.QUERY_TOO_LONG
            );
        }
        if (query.isBlank()) {
            return UserSearchCriteria.empty();
        }

        if (query.startsWith("@")) {
            return normalizeUsernameOnly(query.substring(1));
        }
        if (queryLength < MINIMUM_TERM_CODE_POINTS) {
            return UserSearchCriteria.empty();
        }

        return UserSearchCriteria.ordinary(
                canonicalUsernameOrNull(query),
                query
        );
    }

    private UserSearchCriteria normalizeUsernameOnly(String usernameInput) {
        if (codePointLength(usernameInput) < MINIMUM_TERM_CODE_POINTS) {
            return UserSearchCriteria.empty();
        }

        String canonicalUsername = canonicalUsernameOrNull(usernameInput);
        if (canonicalUsername == null) {
            throw new UserSearchInputException(
                    UserSearchInputFailureReason.INVALID_USERNAME_SEARCH
            );
        }
        return UserSearchCriteria.usernameOnly(canonicalUsername);
    }

    private String canonicalUsernameOrNull(String input) {
        if (!ASCII_USERNAME_INPUT.matcher(input).matches()) {
            return null;
        }

        String canonical = input.toLowerCase(Locale.ROOT);
        try {
            UserProfile.validateUsername(canonical);
            return canonical;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private int codePointLength(String value) {
        return value.codePointCount(0, value.length());
    }
}
