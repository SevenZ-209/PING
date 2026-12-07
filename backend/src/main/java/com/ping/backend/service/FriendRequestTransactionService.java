package com.ping.backend.service;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.FriendRequestParticipants;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

@Service
public class FriendRequestTransactionService {

    private static final Duration DECLINE_COOLDOWN = Duration.ofHours(24);

    private final UserRepository userRepository;

    private final UserProfileRepository userProfileRepository;

    private final UserBlockRepository userBlockRepository;

    private final FriendshipRepository friendshipRepository;

    private final FriendRequestRepository friendRequestRepository;

    private final RelationshipAdvisoryLock advisoryLock;

    private final Clock clock;

    public FriendRequestTransactionService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            UserBlockRepository userBlockRepository,
            FriendshipRepository friendshipRepository,
            FriendRequestRepository friendRequestRepository,
            RelationshipAdvisoryLock advisoryLock,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.userBlockRepository = userBlockRepository;
        this.friendshipRepository = friendshipRepository;
        this.friendRequestRepository = friendRequestRepository;
        this.advisoryLock = advisoryLock;
        this.clock = clock;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public UUID send(UUID actorId, UUID recipientId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(recipientId, "recipientId is required");

        if (actorId.equals(recipientId)) {
            throw failure(FriendRequestFailureReason.SELF_REQUEST);
        }

        if (!isEligibleWithoutCaching(actorId)) {
            throw failure(FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        UserPair pair = UserPair.of(actorId, recipientId);
        advisoryLock.acquire(pair);

        if (!isEligible(actorId)) {
            throw failure(FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        if (!isEligible(recipientId)) {
            throw failure(FriendRequestFailureReason.TARGET_UNAVAILABLE);
        }

        if (userBlockRepository.existsEitherDirection(
                actorId,
                recipientId
        )) {
            throw failure(FriendRequestFailureReason.TARGET_UNAVAILABLE);
        }

        if (friendshipRepository.existsActiveByPair(pair)) {
            throw failure(FriendRequestFailureReason.ALREADY_FRIENDS);
        }

        if (friendRequestRepository.findPendingByPair(pair).isPresent()) {
            throw failure(FriendRequestFailureReason.PENDING_REQUEST_EXISTS);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        enforceDeclineCooldown(actorId, recipientId, pair, now);

        UUID requestId = UUID.randomUUID();
        FriendRequest request = FriendRequest.create(
                requestId,
                actorId,
                recipientId,
                now
        );

        friendRequestRepository.persist(request);
        friendRequestRepository.flush();

        return requestId;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public UUID accept(UUID actorId, UUID requestId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(requestId, "requestId is required");

        LockedRequest lockedRequest = lockPendingRequest(
                actorId,
                requestId,
                RequiredActor.RECIPIENT
        );
        FriendRequest request = lockedRequest.request();
        UserPair pair = lockedRequest.pair();

        if (!isEligible(actorId)) {
            throw failure(FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        if (!isEligible(request.getRequesterId())) {
            throw failure(FriendRequestFailureReason.TARGET_UNAVAILABLE);
        }

        if (userBlockRepository.existsEitherDirection(
                request.getRequesterId(),
                request.getRecipientId()
        )) {
            throw failure(FriendRequestFailureReason.TARGET_UNAVAILABLE);
        }

        if (friendshipRepository.existsActiveByPair(pair)) {
            throw failure(FriendRequestFailureReason.ALREADY_FRIENDS);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        request.accept(now);

        UUID friendshipId = UUID.randomUUID();
        Friendship friendship = Friendship.create(
                friendshipId,
                request.getRequesterId(),
                request.getRecipientId(),
                now
        );
        friendshipRepository.persist(friendship);
        friendshipRepository.flush();

        return friendshipId;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void decline(UUID actorId, UUID requestId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(requestId, "requestId is required");

        FriendRequest request = lockPendingRequest(
                actorId,
                requestId,
                RequiredActor.RECIPIENT
        ).request();

        if (!userRepository.existsById(actorId)) {
            throw failure(FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        request.decline(now);
        friendRequestRepository.flush();
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void cancel(UUID actorId, UUID requestId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(requestId, "requestId is required");

        FriendRequest request = lockPendingRequest(
                actorId,
                requestId,
                RequiredActor.REQUESTER
        ).request();

        if (!userRepository.existsById(actorId)) {
            throw failure(FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        request.cancel(now);
        friendRequestRepository.flush();
    }

    private LockedRequest lockPendingRequest(
            UUID actorId,
            UUID requestId,
            RequiredActor requiredActor
    ) {
        FriendRequestParticipants participants = friendRequestRepository
                .findParticipantsById(requestId)
                .orElseThrow(() -> failure(
                        FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
                ));
        if (!hasRequiredRole(
                actorId,
                participants.requesterId(),
                participants.recipientId(),
                requiredActor
        )) {
            throw failure(FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE);
        }
        UserPair pair = UserPair.of(
                participants.requesterId(),
                participants.recipientId()
        );

        advisoryLock.acquire(pair);

        FriendRequest request = friendRequestRepository.findById(requestId)
                .orElseThrow(() -> failure(
                        FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
                ));

        if (!request.getRequesterId().equals(participants.requesterId())
                || !request.getRecipientId().equals(
                        participants.recipientId()
                )) {
            throw failure(
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );
        }

        if (!hasRequiredRole(
                actorId,
                request.getRequesterId(),
                request.getRecipientId(),
                requiredActor
        )) {
            throw failure(
                    FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
            );
        }

        if (!request.isPending()) {
            throw failure(FriendRequestFailureReason.REQUEST_NOT_PENDING);
        }

        return new LockedRequest(request, pair);
    }

    private boolean hasRequiredRole(
            UUID actorId,
            UUID requesterId,
            UUID recipientId,
            RequiredActor requiredActor
    ) {
        UUID requiredActorId = requiredActor == RequiredActor.RECIPIENT
                ? recipientId
                : requesterId;
        return actorId.equals(requiredActorId);
    }

    private boolean isEligibleWithoutCaching(UUID userId) {
        return userRepository.existsByIdAndEmailVerifiedAtIsNotNull(userId)
                && userProfileRepository.existsById(userId);
    }

    private boolean isEligible(UUID userId) {
        User user = userRepository.findById(userId).orElse(null);

        return user != null
                && user.getEmailVerifiedAt() != null
                && userProfileRepository.existsById(userId);
    }

    private void enforceDeclineCooldown(
            UUID actorId,
            UUID recipientId,
            UserPair pair,
            Instant now
    ) {
        friendRequestRepository.findLatestDeclinedResolvedAt(
                actorId,
                recipientId
        ).ifPresent(declinedAt -> {
            if (!now.isBefore(declinedAt.plus(DECLINE_COOLDOWN))) {
                return;
            }

            if (friendshipRepository.existsCreatedAtOrAfter(
                    pair,
                    declinedAt
            )) {
                return;
            }

            throw failure(
                    FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE
            );
        });
    }

    private FriendRequestException failure(
            FriendRequestFailureReason reason
    ) {
        return new FriendRequestException(reason);
    }

    private enum RequiredActor {
        REQUESTER,
        RECIPIENT
    }

    private record LockedRequest(FriendRequest request, UserPair pair) {
    }
}
