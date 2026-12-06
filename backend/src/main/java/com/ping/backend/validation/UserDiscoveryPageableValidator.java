package com.ping.backend.validation;

import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
public class UserDiscoveryPageableValidator {

    public static final int MAXIMUM_PAGE_SIZE = 50;
    public static final long MAXIMUM_OFFSET = 10_000;

    public void validate(Pageable pageable) {
        Objects.requireNonNull(pageable, "pageable is required");
        if (pageable.isUnpaged()) {
            throw new IllegalArgumentException("pageable must be paged");
        }
        if (pageable.getSort().isSorted()) {
            throw new IllegalArgumentException(
                    "pageable sort is not supported"
            );
        }
        int pageSize = pageable.getPageSize();
        if (pageSize <= 0 || pageSize > MAXIMUM_PAGE_SIZE) {
            throw new IllegalArgumentException(
                    "pageable size must be between 1 and 50"
            );
        }
        long offset = pageable.getOffset();
        if (offset < 0 || offset > MAXIMUM_OFFSET) {
            throw new IllegalArgumentException(
                    "pageable offset must be between 0 and 10000"
            );
        }
    }
}
