package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

@Service
public class SocialProfileTransactionService {

    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final Clock clock;

    public SocialProfileTransactionService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.clock = clock;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void updateDisplayName(
            UUID actorId,
            String normalizedDisplayName
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(
                normalizedDisplayName,
                "normalizedDisplayName is required"
        );

        userProfileRepository.findByIdForUpdate(actorId)
                .orElseThrow(SocialProfileTransactionService::ineligibleActor);
        User actor = userRepository.findByIdForUpdate(actorId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .orElseThrow(SocialProfileTransactionService::ineligibleActor);
        if (actor.getDisplayName().equals(normalizedDisplayName)) {
            return;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        actor.updateDisplayName(normalizedDisplayName, now);
        userRepository.flush();
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void updateBio(UUID actorId, String normalizedBio) {
        Objects.requireNonNull(actorId, "actorId is required");

        UserProfile profile = userProfileRepository
                .findByIdForUpdate(actorId)
                .orElseThrow(SocialProfileTransactionService::ineligibleActor);
        if (userRepository.findById(actorId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .isEmpty()) {
            throw ineligibleActor();
        }
        if (Objects.equals(profile.getBio(), normalizedBio)) {
            return;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        profile.updateBio(normalizedBio, now);
        userProfileRepository.flush();
    }

    private static SocialProfileException ineligibleActor() {
        return new SocialProfileException(
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );
    }
}
