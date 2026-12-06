package com.ping.backend.repository;

import java.util.Objects;

public record UserSearchCriteria(
        Mode mode,
        String canonicalUsername,
        String displayNameTerm
) {

    public UserSearchCriteria {
        Objects.requireNonNull(mode, "mode is required");
        switch (mode) {
            case EMPTY -> {
                if (canonicalUsername != null || displayNameTerm != null) {
                    throw new IllegalArgumentException(
                            "empty search must not have search values"
                    );
                }
            }
            case USERNAME_ONLY -> {
                Objects.requireNonNull(
                        canonicalUsername,
                        "canonicalUsername is required"
                );
                if (displayNameTerm != null) {
                    throw new IllegalArgumentException(
                            "username-only search must not have a pattern"
                    );
                }
            }
            case ORDINARY -> Objects.requireNonNull(
                    displayNameTerm,
                    "displayNameTerm is required"
            );
        }
    }

    public static UserSearchCriteria empty() {
        return new UserSearchCriteria(Mode.EMPTY, null, null);
    }

    public static UserSearchCriteria usernameOnly(String canonicalUsername) {
        return new UserSearchCriteria(
                Mode.USERNAME_ONLY,
                canonicalUsername,
                null
        );
    }

    public static UserSearchCriteria ordinary(
            String canonicalUsername,
            String displayNameTerm
    ) {
        return new UserSearchCriteria(
                Mode.ORDINARY,
                canonicalUsername,
                displayNameTerm
        );
    }

    public enum Mode {
        EMPTY,
        USERNAME_ONLY,
        ORDINARY
    }
}
