package com.ping.backend.service;

import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;

@Service
public class PingActorAuthorizationService {

    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;

    public PingActorAuthorizationService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
    }

    public void requireExistingActor(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId is required");
        if (!userRepository.existsById(actorId)) {
            throw new CurrentUserNotFoundException();
        }
    }

    public void requireSociallyEligibleActor(UUID actorId) {
        requireExistingActor(actorId);
        if (!isSociallyEligible(actorId)) {
            throw new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE);
        }
    }

    public boolean isSociallyEligible(UUID userId) {
        Objects.requireNonNull(userId, "userId is required");
        return userRepository.existsByIdAndEmailVerifiedAtIsNotNull(userId)
                && userProfileRepository.existsById(userId);
    }

    public boolean isHostSociallyEligible(UUID creatorId) {
        Objects.requireNonNull(creatorId, "creatorId is required");
        return isSociallyEligible(creatorId);
    }
}
