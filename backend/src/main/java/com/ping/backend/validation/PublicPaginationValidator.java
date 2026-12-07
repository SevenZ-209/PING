package com.ping.backend.validation;

import com.ping.backend.exception.InvalidPaginationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

@Component
public class PublicPaginationValidator {

    public static final int DEFAULT_PAGE = 0;
    public static final int DEFAULT_SIZE = 20;
    public static final int MAXIMUM_SIZE = 50;
    public static final long MAXIMUM_OFFSET = 10_000;

    public Pageable create(Integer requestedPage, Integer requestedSize) {
        return create(requestedPage, requestedSize, null);
    }

    public Pageable create(
            Integer requestedPage,
            Integer requestedSize,
            String requestedSort
    ) {
        int page = requestedPage == null ? DEFAULT_PAGE : requestedPage;
        int size = requestedSize == null ? DEFAULT_SIZE : requestedSize;

        if (page < 0 || size < 1 || size > MAXIMUM_SIZE
                || requestedSort != null) {
            throw new InvalidPaginationException();
        }

        long offset;
        try {
            offset = Math.multiplyExact((long) page, (long) size);
        } catch (ArithmeticException exception) {
            throw new InvalidPaginationException();
        }
        if (offset > MAXIMUM_OFFSET) {
            throw new InvalidPaginationException();
        }

        return PageRequest.of(page, size);
    }
}
