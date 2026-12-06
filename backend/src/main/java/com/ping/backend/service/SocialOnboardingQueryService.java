package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;
import java.util.UUID;

@Service
public class SocialOnboardingQueryService {

    private final UserRepository userRepository;

    private final UserProfileRepository userProfileRepository;

    public SocialOnboardingQueryService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public boolean isOnboardingCompleted(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId is required");
        requireCompatibleReadTransaction();

        User actor = userRepository.findById(actorId)
                .orElseThrow(() -> new SocialOnboardingException(
                        SocialOnboardingFailureReason.ACTOR_NOT_ELIGIBLE
                ));
        if (actor.getEmailVerifiedAt() == null) {
            return false;
        }

        return userProfileRepository.existsById(actorId);
    }

    private void requireCompatibleReadTransaction() {
        if (!TransactionSynchronizationManager
                .isActualTransactionActive()) {
            return;
        }

        Integer isolation = TransactionSynchronizationManager
                .getCurrentTransactionIsolationLevel();
        if (!TransactionSynchronizationManager
                .isCurrentTransactionReadOnly()
                || !Objects.equals(
                isolation,
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        )) {
            throw new IllegalTransactionStateException(
                    "Onboarding status queries require a read-only "
                            + "REPEATABLE_READ transaction"
            );
        }
    }
}
