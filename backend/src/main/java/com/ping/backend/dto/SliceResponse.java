package com.ping.backend.dto;

import org.springframework.data.domain.Slice;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

public record SliceResponse<T>(
        List<T> items,
        int page,
        int size,
        boolean hasNext
) {

    public SliceResponse {
        items = List.copyOf(Objects.requireNonNull(items, "items is required"));
        if (page < 0) {
            throw new IllegalArgumentException("page must not be negative");
        }
        if (size < 1) {
            throw new IllegalArgumentException("size must be positive");
        }
    }

    public static <S, T> SliceResponse<T> from(
            Slice<S> slice,
            Function<S, T> mapper
    ) {
        Objects.requireNonNull(slice, "slice is required");
        Objects.requireNonNull(mapper, "mapper is required");
        return new SliceResponse<>(
                slice.getContent().stream().map(mapper).toList(),
                slice.getNumber(),
                slice.getSize(),
                slice.hasNext()
        );
    }
}
