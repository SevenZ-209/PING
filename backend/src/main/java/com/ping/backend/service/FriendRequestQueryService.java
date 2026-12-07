package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.PendingFriendRequestCandidate;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.FriendRequestSummary;
import com.ping.backend.validation.UserDiscoveryPageableValidator;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class FriendRequestQueryService {

    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final FriendRequestRepository friendRequestRepository;
    private final UserDiscoveryPageableValidator pageableValidator;

    public FriendRequestQueryService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            FriendRequestRepository friendRequestRepository,
            UserDiscoveryPageableValidator pageableValidator
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.friendRequestRepository = friendRequestRepository;
        this.pageableValidator = pageableValidator;
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public Slice<FriendRequestSummary> getIncomingRequests(
            UUID actorId,
            Pageable pageable
    ) {
        return getPendingRequests(
                actorId,
                pageable,
                friendRequestRepository::findVisibleIncomingPending
        );
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public Slice<FriendRequestSummary> getOutgoingRequests(
            UUID actorId,
            Pageable pageable
    ) {
        return getPendingRequests(
                actorId,
                pageable,
                friendRequestRepository::findVisibleOutgoingPending
        );
    }

    private Slice<FriendRequestSummary> getPendingRequests(
            UUID actorId,
            Pageable pageable,
            BiFunction<
                    UUID,
                    Pageable,
                    Slice<PendingFriendRequestCandidate>
            > candidateQuery
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        pageableValidator.validate(pageable);
        requireCompatibleReadTransaction();
        requireEligibleActor(actorId);

        Slice<PendingFriendRequestCandidate> candidates = candidateQuery.apply(
                actorId,
                pageable
        );
        if (candidates.isEmpty()) {
            return new SliceImpl<>(List.of(), pageable, candidates.hasNext());
        }

        List<UUID> counterpartIds = candidates.getContent().stream()
                .map(PendingFriendRequestCandidate::counterpartId)
                .distinct()
                .toList();
        Map<UUID, User> users = userRepository.findAllById(counterpartIds)
                .stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        Map<UUID, UserProfile> profiles = userProfileRepository
                .findAllById(counterpartIds)
                .stream()
                .collect(Collectors.toMap(
                        UserProfile::getUserId,
                        Function.identity()
                ));

        List<FriendRequestSummary> summaries = candidates.getContent().stream()
                .map(candidate -> summary(candidate, users, profiles))
                .toList();
        return new SliceImpl<>(summaries, pageable, candidates.hasNext());
    }

    private void requireEligibleActor(UUID actorId) {
        boolean verified = userRepository.findById(actorId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .isPresent();
        if (!verified || !userProfileRepository.existsById(actorId)) {
            throw new FriendRequestException(
                    FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
            );
        }
    }

    private FriendRequestSummary summary(
            PendingFriendRequestCandidate candidate,
            Map<UUID, User> users,
            Map<UUID, UserProfile> profiles
    ) {
        Objects.requireNonNull(candidate, "candidate is required");
        UUID counterpartId = candidate.counterpartId();
        User user = users.get(counterpartId);
        if (user == null || user.getEmailVerifiedAt() == null) {
            throw new IllegalStateException(
                    "Selected friend request counterpart is unavailable: "
                            + counterpartId
            );
        }
        UserProfile profile = profiles.get(counterpartId);
        if (profile == null) {
            throw new IllegalStateException(
                    "Selected friend request counterpart profile is missing: "
                            + counterpartId
            );
        }
        return new FriendRequestSummary(
                candidate.requestId(),
                counterpartId,
                profile.getUsername(),
                user.getDisplayName(),
                candidate.createdAt()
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
                    "Friend request queries require a read-only "
                            + "REPEATABLE_READ transaction"
            );
        }
    }
}
