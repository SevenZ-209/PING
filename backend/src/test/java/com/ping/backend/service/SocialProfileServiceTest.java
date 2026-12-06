package com.ping.backend.service;

import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;

@ExtendWith(MockitoExtension.class)
class SocialProfileServiceTest {

    private static final UUID ACTOR_ID = new UUID(0, 1);

    @Mock
    private SocialProfileTransactionService transactionService;

    private SocialProfileService service;

    @BeforeEach
    void setUp() {
        service = new SocialProfileService(transactionService);
    }

    @Test
    void updateDisplayName_validInput_delegatesNormalizedValue() {
        service.updateDisplayName(ACTOR_ID, "  Nguyễn  An  ");

        verify(transactionService).updateDisplayName(
                ACTOR_ID,
                "Nguyễn  An"
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\u2003"})
    void updateDisplayName_invalidInput_mapsFailure(String displayName) {
        assertFailure(
                () -> service.updateDisplayName(ACTOR_ID, displayName),
                SocialProfileFailureReason.INVALID_DISPLAY_NAME
        );

        verifyNoInteractions(transactionService);
    }

    @Test
    void updateDisplayName_oversized_mapsFailureWithCause() {
        assertThatThrownBy(() -> service.updateDisplayName(
                ACTOR_ID,
                "a".repeat(101)
        )).isInstanceOfSatisfying(
                SocialProfileException.class,
                failure -> {
                    assertThat(failure.getReason()).isEqualTo(
                            SocialProfileFailureReason.INVALID_DISPLAY_NAME
                    );
                    assertThat(failure.getCause())
                            .isInstanceOf(IllegalArgumentException.class);
                }
        );
    }

    @Test
    void updateBio_validAndBlankValues_delegateCanonicalValues() {
        service.updateBio(ACTOR_ID, "  Cà phê?  ");
        service.updateBio(ACTOR_ID, " \u2003 ");
        service.updateBio(ACTOR_ID, null);

        verify(transactionService).updateBio(ACTOR_ID, "  Cà phê?  ");
        verify(transactionService, times(2)).updateBio(ACTOR_ID, null);
    }

    @Test
    void updateBio_oversized_mapsFailure() {
        assertFailure(
                () -> service.updateBio(ACTOR_ID, "🚀".repeat(161)),
                SocialProfileFailureReason.INVALID_BIO
        );

        verifyNoInteractions(transactionService);
    }

    @Test
    void workerFailure_propagatesUnchanged() {
        RuntimeException failure = new RuntimeException("persistence failure");
        doThrow(failure).when(transactionService)
                .updateDisplayName(ACTOR_ID, "Valid");

        assertThatThrownBy(() ->
                service.updateDisplayName(ACTOR_ID, "Valid")
        ).isSameAs(failure);
    }

    @Test
    void nullActor_rejectsBeforeValidationOrDelegation() {
        assertThatThrownBy(() -> service.updateDisplayName(null, "Valid"))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("actorId is required");
        assertThatThrownBy(() -> service.updateBio(null, "Valid"))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("actorId is required");

        verifyNoInteractions(transactionService);
    }

    private void assertFailure(
            ThrowingCall operation,
            SocialProfileFailureReason reason
    ) {
        assertThatThrownBy(operation::invoke)
                .isInstanceOfSatisfying(
                        SocialProfileException.class,
                        failure -> assertThat(failure.getReason())
                                .isEqualTo(reason)
                );
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
