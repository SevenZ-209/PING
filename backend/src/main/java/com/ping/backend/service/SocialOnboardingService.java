package com.ping.backend.service;

import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import com.ping.backend.validation.UsernameNormalizer;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

@Service
public class SocialOnboardingService {

    private static final String USERNAME_CONSTRAINT =
            "uq_user_profiles_username";

    private static final String UNIQUE_VIOLATION_SQL_STATE = "23505";

    private final UsernameNormalizer usernameNormalizer;

    private final SocialOnboardingTransactionService transactionService;

    public SocialOnboardingService(
            UsernameNormalizer usernameNormalizer,
            SocialOnboardingTransactionService transactionService
    ) {
        this.usernameNormalizer = usernameNormalizer;
        this.transactionService = transactionService;
    }

    @Transactional(propagation = Propagation.NEVER)
    public void completeOnboarding(UUID actorId, String rawUsername) {
        Objects.requireNonNull(actorId, "actorId is required");
        String canonicalUsername = usernameNormalizer.normalize(rawUsername);

        try {
            transactionService.completeOnboarding(
                    actorId,
                    canonicalUsername
            );
        } catch (DataIntegrityViolationException exception) {
            if (isUsernameConflict(exception)) {
                throw new SocialOnboardingException(
                        SocialOnboardingFailureReason.USERNAME_TAKEN,
                        exception
                );
            }

            throw exception;
        }
    }

    private boolean isUsernameConflict(Throwable failure) {
        Throwable current = failure;

        while (current != null) {
            if (current instanceof ConstraintViolationException violation) {
                SQLException sqlException = violation.getSQLException();

                return USERNAME_CONSTRAINT.equals(
                        violation.getConstraintName()
                ) && sqlException != null
                        && UNIQUE_VIOLATION_SQL_STATE.equals(
                                sqlException.getSQLState()
                        );
            }

            current = current.getCause();
        }

        return false;
    }
}
