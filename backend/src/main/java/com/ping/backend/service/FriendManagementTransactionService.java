package com.ping.backend.service;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.FriendshipEndReason;
import com.ping.backend.entity.UserBlock;
import com.ping.backend.entity.UserBlockId;
import com.ping.backend.entity.UserPair;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.repository.UserProfileRepository;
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
public class FriendManagementTransactionService {

    private final UserRepository userRepository;

    private final UserProfileRepository userProfileRepository;

    private final FriendshipRepository friendshipRepository;

    private final FriendRequestRepository friendRequestRepository;

    private final UserBlockRepository userBlockRepository;

    private final RelationshipAdvisoryLock advisoryLock;

    private final Clock clock;

    public FriendManagementTransactionService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            FriendshipRepository friendshipRepository,
            FriendRequestRepository friendRequestRepository,
            UserBlockRepository userBlockRepository,
            RelationshipAdvisoryLock advisoryLock,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.friendshipRepository = friendshipRepository;
        this.friendRequestRepository = friendRequestRepository;
        this.userBlockRepository = userBlockRepository;
        this.advisoryLock = advisoryLock;
        this.clock = clock;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void unfriend(UUID actorId, UUID otherUserId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(otherUserId, "otherUserId is required");

        if (actorId.equals(otherUserId)) {
            throw failure(FriendManagementFailureReason.SELF_TARGET);
        }

        UserPair pair = UserPair.of(actorId, otherUserId);
        advisoryLock.acquire(pair);

        if (!userRepository.existsById(actorId)) {
            throw failure(FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        Friendship friendship = friendshipRepository.findActiveByPair(pair)
                .orElse(null);
        if (friendship == null) {
            return;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        friendship.end(actorId, FriendshipEndReason.UNFRIENDED, now);
        friendshipRepository.flush();
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void block(UUID actorId, UUID targetId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(targetId, "targetId is required");

        if (actorId.equals(targetId)) {
            throw failure(FriendManagementFailureReason.SELF_TARGET);
        }

        UserPair pair = UserPair.of(actorId, targetId);
        advisoryLock.acquire(pair);

        if (!userRepository.existsById(actorId)) {
            throw failure(FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        if (!userRepository.existsById(targetId)) {
            throw failure(FriendManagementFailureReason.TARGET_UNAVAILABLE);
        }

        UserBlockId blockId = new UserBlockId(actorId, targetId);
        if (userBlockRepository.existsById(blockId)) {
            return;
        }

        Friendship friendship = friendshipRepository.findActiveByPair(pair)
                .orElse(null);
        FriendRequest pendingRequest = friendRequestRepository
                .findPendingByPair(pair)
                .orElse(null);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        if (friendship != null) {
            friendship.end(actorId, FriendshipEndReason.BLOCKED, now);
        }
        if (pendingRequest != null) {
            pendingRequest.markBlocked(now);
        }

        userBlockRepository.persist(UserBlock.create(
                actorId,
                targetId,
                now
        ));
        userBlockRepository.flush();
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void unblock(UUID actorId, UUID targetId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(targetId, "targetId is required");

        if (actorId.equals(targetId)) {
            throw failure(FriendManagementFailureReason.SELF_TARGET);
        }

        UserPair pair = UserPair.of(actorId, targetId);
        advisoryLock.acquire(pair);

        if (!userRepository.existsById(actorId)) {
            throw failure(FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        UserBlockId blockId = new UserBlockId(actorId, targetId);
        UserBlock block = userBlockRepository.findById(blockId).orElse(null);
        if (block == null) {
            return;
        }

        userBlockRepository.delete(block);
        userBlockRepository.flush();
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void updateFriendListVisibility(
            UUID actorId,
            FriendListVisibility visibility
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(visibility, "visibility is required");

        User actor = userRepository.findById(actorId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .orElseThrow(() -> failure(
                        FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
                ));
        UserProfile profile = userProfileRepository
                .findByIdForUpdate(actor.getId())
                .orElseThrow(() -> failure(
                        FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
                ));
        if (profile.getFriendListVisibility() == visibility) {
            return;
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        profile.updateFriendListVisibility(visibility, now);
        userProfileRepository.flush();
    }

    private FriendManagementException failure(
            FriendManagementFailureReason reason
    ) {
        return new FriendManagementException(reason);
    }
}
