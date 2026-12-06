package com.ping.backend.validation;

import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.regex.Pattern;

@Component
public class UsernameNormalizer {

    private static final Pattern ALLOWED_INPUT =
            Pattern.compile("[A-Za-z0-9._]+");

    public String normalize(String rawUsername) {
        if (rawUsername == null) {
            throw invalidUsername();
        }

        String stripped = rawUsername.strip();
        if (stripped.isEmpty()
                || stripped.charAt(0) == '@'
                || !ALLOWED_INPUT.matcher(stripped).matches()) {
            throw invalidUsername();
        }

        String canonicalUsername = stripped.toLowerCase(Locale.ROOT);
        try {
            UserProfile.validateUsername(canonicalUsername);
        } catch (IllegalArgumentException exception) {
            throw new SocialOnboardingException(
                    SocialOnboardingFailureReason.INVALID_USERNAME,
                    exception
            );
        }

        return canonicalUsername;
    }

    private SocialOnboardingException invalidUsername() {
        return new SocialOnboardingException(
                SocialOnboardingFailureReason.INVALID_USERNAME
        );
    }
}
