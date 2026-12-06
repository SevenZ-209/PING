package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserPair;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.OwnSocialProfile;
import com.ping.backend.service.model.VisibleSocialProfile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

@Service
public class SocialProfileQueryService {

    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final FriendshipRepository friendshipRepository;
    private final UserBlockRepository userBlockRepository;

    public SocialProfileQueryService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            FriendshipRepository friendshipRepository,
            UserBlockRepository userBlockRepository
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.friendshipRepository = friendshipRepository;
        this.userBlockRepository = userBlockRepository;
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public OwnSocialProfile getOwnSocialProfile(UUID actorId) {
        Objects.requireNonNull(actorId, "actorId is required");
        requireCompatibleReadTransaction();

        SocialAccount actor = socialAccount(actorId)
                .orElseThrow(SocialProfileQueryService::ineligibleActor);
        return new OwnSocialProfile(
                actorId,
                actor.profile().getUsername(),
                actor.user().getDisplayName(),
                actor.profile().getBio(),
                actor.profile().getAvatarObjectKey(),
                actor.profile().getFriendListVisibility(),
                friendshipRepository.countActiveForUser(actorId)
        );
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public VisibleSocialProfile getVisibleSocialProfile(
            UUID viewerId,
            UUID targetId
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(targetId, "targetId is required");
        requireCompatibleReadTransaction();

        SocialAccount viewer = socialAccount(viewerId)
                .orElseThrow(SocialProfileQueryService::ineligibleActor);
        if (viewerId.equals(targetId)) {
            return visibleProfile(
                    viewer,
                    OptionalLong.of(
                            friendshipRepository.countActiveForUser(viewerId)
                    )
            );
        }

        SocialAccount target = socialAccount(targetId)
                .orElseThrow(SocialProfileQueryService::inaccessibleProfile);
        if (userBlockRepository.existsEitherDirection(viewerId, targetId)) {
            throw inaccessibleProfile();
        }

        OptionalLong friendCount = OptionalLong.empty();
        if (friendshipRepository.existsActiveByPair(
                UserPair.of(viewerId, targetId)
        )) {
            friendCount = OptionalLong.of(
                    friendshipRepository.countVisibleActiveFriendUserIds(
                            targetId,
                            viewerId
                    )
            );
        }
        return visibleProfile(target, friendCount);
    }

    private Optional<SocialAccount> socialAccount(UUID userId) {
        return userRepository.findById(userId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .flatMap(user -> userProfileRepository.findById(userId)
                        .map(profile -> new SocialAccount(user, profile)));
    }

    private VisibleSocialProfile visibleProfile(
            SocialAccount account,
            OptionalLong friendCount
    ) {
        return new VisibleSocialProfile(
                account.user().getId(),
                account.profile().getUsername(),
                account.user().getDisplayName(),
                account.profile().getBio(),
                account.profile().getAvatarObjectKey(),
                friendCount
        );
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
                    "Social profile queries require a read-only "
                            + "REPEATABLE_READ transaction"
            );
        }
    }

    private static SocialProfileException ineligibleActor() {
        return new SocialProfileException(
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );
    }

    private static SocialProfileException inaccessibleProfile() {
        return new SocialProfileException(
                SocialProfileFailureReason.PROFILE_NOT_ACCESSIBLE
        );
    }

    private record SocialAccount(User user, UserProfile profile) {
    }
}
