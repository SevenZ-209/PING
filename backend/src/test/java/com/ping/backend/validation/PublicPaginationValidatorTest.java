package com.ping.backend.validation;

import com.ping.backend.exception.InvalidPaginationException;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PublicPaginationValidatorTest {

    private final PublicPaginationValidator validator =
            new PublicPaginationValidator();

    @Test
    void create_missingValuesUsesApprovedDefaults() {
        Pageable result = validator.create(null, null);

        assertThat(result.getPageNumber()).isZero();
        assertThat(result.getPageSize()).isEqualTo(20);
        assertThat(result.getSort().isUnsorted()).isTrue();
    }

    @Test
    void create_acceptsMinimumPageAndSize() {
        Pageable result = validator.create(0, 1);

        assertThat(result.getPageNumber()).isZero();
        assertThat(result.getPageSize()).isOne();
    }

    @Test
    void create_acceptsMaximumSize() {
        assertThat(validator.create(0, 50).getPageSize()).isEqualTo(50);
    }

    @Test
    void create_acceptsExactMaximumOffset() {
        Pageable result = validator.create(200, 50);

        assertThat(result.getOffset()).isEqualTo(10_000);
    }

    @Test
    void create_rejectsOffsetAboveMaximum() {
        assertInvalid(() -> validator.create(201, 50));
    }

    @Test
    void create_rejectsNegativePage() {
        assertInvalid(() -> validator.create(-1, 20));
    }

    @Test
    void create_rejectsZeroSize() {
        assertInvalid(() -> validator.create(0, 0));
    }

    @Test
    void create_rejectsNegativeSize() {
        assertInvalid(() -> validator.create(0, -1));
    }

    @Test
    void create_rejectsSizeAboveMaximum() {
        assertInvalid(() -> validator.create(0, 51));
    }

    @Test
    void create_rejectsLargeNumericOffsetWithoutOverflow() {
        assertInvalid(() -> validator.create(Integer.MAX_VALUE, 50));
    }

    @Test
    void create_rejectsCallerProvidedSort() {
        assertInvalid(() -> validator.create(0, 20, "username,asc"));
    }

    private void assertInvalid(Runnable invocation) {
        assertThatThrownBy(invocation::run)
                .isInstanceOf(InvalidPaginationException.class);
    }
}
