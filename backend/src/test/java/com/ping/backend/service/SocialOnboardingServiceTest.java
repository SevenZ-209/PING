package com.ping.backend.service;

import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import com.ping.backend.validation.UsernameNormalizer;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SocialOnboardingServiceTest {

    private static final UUID ACTOR_ID = UUID.randomUUID();

    @Mock
    private UsernameNormalizer usernameNormalizer;

    @Mock
    private SocialOnboardingTransactionService transactionService;

    private SocialOnboardingService service;

    @BeforeEach
    void setUp() {
        service = new SocialOnboardingService(
                usernameNormalizer,
                transactionService
        );
    }

    @Test
    void completeOnboarding_validInput_delegatesCanonicalUsername() {
        when(usernameNormalizer.normalize(" Ping.User "))
                .thenReturn("ping.user");

        service.completeOnboarding(ACTOR_ID, " Ping.User ");

        verify(transactionService).completeOnboarding(
                ACTOR_ID,
                "ping.user"
        );
    }

    @Test
    void completeOnboarding_nullActor_rejectsBeforeNormalization() {
        assertThatThrownBy(() ->
                service.completeOnboarding(null, "ping.user")
        ).isInstanceOf(NullPointerException.class)
                .hasMessage("actorId is required");

        verifyNoInteractions(usernameNormalizer, transactionService);
    }

    @Test
    void completeOnboarding_normalizationFailure_propagates() {
        SocialOnboardingException failure = new SocialOnboardingException(
                SocialOnboardingFailureReason.INVALID_USERNAME
        );
        when(usernameNormalizer.normalize("invalid"))
                .thenThrow(failure);

        assertThatThrownBy(() ->
                service.completeOnboarding(ACTOR_ID, "invalid")
        ).isSameAs(failure);

        verifyNoInteractions(transactionService);
    }

    @Test
    void completeOnboarding_businessFailure_propagates() {
        when(usernameNormalizer.normalize("ping.user"))
                .thenReturn("ping.user");
        SocialOnboardingException failure = new SocialOnboardingException(
                SocialOnboardingFailureReason.ALREADY_ONBOARDED
        );
        doThrow(failure).when(transactionService)
                .completeOnboarding(ACTOR_ID, "ping.user");

        assertThatThrownBy(() ->
                service.completeOnboarding(ACTOR_ID, "ping.user")
        ).isSameAs(failure);
    }

    @Test
    void completeOnboarding_exactUsernameConflict_translatesWithCause() {
        when(usernameNormalizer.normalize("ping.user"))
                .thenReturn("ping.user");
        DataIntegrityViolationException failure = constraintConflict(
                "uq_user_profiles_username",
                "23505"
        );
        doThrow(failure).when(transactionService)
                .completeOnboarding(ACTOR_ID, "ping.user");

        assertThatThrownBy(() ->
                service.completeOnboarding(ACTOR_ID, "ping.user")
        ).isInstanceOfSatisfying(
                SocialOnboardingException.class,
                exception -> {
                    assertThat(exception.getReason()).isEqualTo(
                            SocialOnboardingFailureReason.USERNAME_TAKEN
                    );
                    assertThat(exception.getCause()).isSameAs(failure);
                }
        );
    }

    @Test
    void completeOnboarding_primaryKeyConflict_propagates() {
        assertUntranslated(constraintConflict("pk_user_profiles", "23505"));
    }

    @Test
    void completeOnboarding_wrongSqlState_propagates() {
        assertUntranslated(constraintConflict(
                "uq_user_profiles_username",
                "23503"
        ));
    }

    @Test
    void completeOnboarding_unknownIntegrityFailure_propagates() {
        assertUntranslated(new DataIntegrityViolationException("failure"));
    }

    private void assertUntranslated(DataIntegrityViolationException failure) {
        when(usernameNormalizer.normalize("ping.user"))
                .thenReturn("ping.user");
        doThrow(failure).when(transactionService)
                .completeOnboarding(ACTOR_ID, "ping.user");

        assertThatThrownBy(() ->
                service.completeOnboarding(ACTOR_ID, "ping.user")
        ).isSameAs(failure);
    }

    private DataIntegrityViolationException constraintConflict(
            String constraint,
            String sqlState
    ) {
        SQLException sqlException = new SQLException("failure", sqlState);
        ConstraintViolationException violation =
                new ConstraintViolationException(
                        "constraint failure",
                        sqlException,
                        constraint
                );
        return new DataIntegrityViolationException(
                "persistence failure",
                violation
        );
    }
}
