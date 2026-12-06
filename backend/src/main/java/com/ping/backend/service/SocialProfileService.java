package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.UUID;

@Service
public class SocialProfileService {

    private final SocialProfileTransactionService transactionService;

    public SocialProfileService(
            SocialProfileTransactionService transactionService
    ) {
        this.transactionService = transactionService;
    }

    @Transactional(propagation = Propagation.NEVER)
    public void updateDisplayName(UUID actorId, String displayName) {
        Objects.requireNonNull(actorId, "actorId is required");
        String normalizedDisplayName;
        try {
            normalizedDisplayName = User.normalizeDisplayName(displayName);
        } catch (IllegalArgumentException exception) {
            throw new SocialProfileException(
                    SocialProfileFailureReason.INVALID_DISPLAY_NAME,
                    exception
            );
        }
        transactionService.updateDisplayName(actorId, normalizedDisplayName);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void updateBio(UUID actorId, String bio) {
        Objects.requireNonNull(actorId, "actorId is required");
        String normalizedBio;
        try {
            normalizedBio = UserProfile.normalizeBio(bio);
        } catch (IllegalArgumentException exception) {
            throw new SocialProfileException(
                    SocialProfileFailureReason.INVALID_BIO,
                    exception
            );
        }
        transactionService.updateBio(actorId, normalizedBio);
    }
}
