package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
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
import java.util.Set;
import java.util.UUID;

@Service
public class SocialOnboardingTransactionService {

    private static final Set<String> RESERVED_USERNAMES = Set.of(
            "ping",
            "admin",
            "administrator",
            "support",
            "official",
            "system",
            "moderator",
            "root",
            "security",
            "help"
    );

    private final UserRepository userRepository;

    private final UserProfileRepository userProfileRepository;

    private final Clock clock;

    public SocialOnboardingTransactionService(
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
    public void completeOnboarding(
            UUID actorId,
            String canonicalUsername
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(
                canonicalUsername,
                "canonicalUsername is required"
        );

        User actor = userRepository.findByIdForUpdate(actorId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .orElseThrow(() -> failure(
                        SocialOnboardingFailureReason.ACTOR_NOT_ELIGIBLE
                ));

        UserProfile existingProfile = userProfileRepository
                .findById(actor.getId())
                .orElse(null);
        if (existingProfile != null) {
            if (existingProfile.getUsername().equals(canonicalUsername)) {
                return;
            }

            throw failure(
                    SocialOnboardingFailureReason.ALREADY_ONBOARDED
            );
        }

        if (RESERVED_USERNAMES.contains(canonicalUsername)) {
            throw failure(SocialOnboardingFailureReason.USERNAME_RESERVED);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        UserProfile profile = UserProfile.create(
                actor.getId(),
                canonicalUsername,
                now
        );
        userProfileRepository.persist(profile);
        userProfileRepository.flush();
    }

    private SocialOnboardingException failure(
            SocialOnboardingFailureReason reason
    ) {
        return new SocialOnboardingException(reason);
    }
}
