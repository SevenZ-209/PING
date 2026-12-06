package com.ping.backend.service;

import com.ping.backend.exception.UserDiscoveryException;
import com.ping.backend.exception.UserDiscoveryFailureReason;
import com.ping.backend.repository.FriendRequestParticipants;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.repository.UserSearchCriteria;
import com.ping.backend.service.model.DiscoveryCandidate;
import com.ping.backend.service.model.DiscoveryResult;
import com.ping.backend.service.model.RelationshipContext;
import com.ping.backend.validation.UserDiscoveryPageableValidator;
import com.ping.backend.validation.UserSearchInputNormalizer;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class UserDiscoveryService {

    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final FriendshipRepository friendshipRepository;
    private final FriendRequestRepository friendRequestRepository;
    private final UserSearchInputNormalizer inputNormalizer;
    private final UserDiscoveryPageableValidator pageableValidator;

    public UserDiscoveryService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            FriendshipRepository friendshipRepository,
            FriendRequestRepository friendRequestRepository,
            UserSearchInputNormalizer inputNormalizer,
            UserDiscoveryPageableValidator pageableValidator
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.friendshipRepository = friendshipRepository;
        this.friendRequestRepository = friendRequestRepository;
        this.inputNormalizer = inputNormalizer;
        this.pageableValidator = pageableValidator;
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public Slice<DiscoveryResult> searchUsers(
            UUID viewerId,
            String rawQuery,
            Pageable pageable
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(rawQuery, "rawQuery is required");
        requireCompatibleReadTransaction();

        UserSearchCriteria criteria = inputNormalizer.normalize(rawQuery);
        pageableValidator.validate(pageable);
        requireEligibleViewer(viewerId);
        if (criteria.mode() == UserSearchCriteria.Mode.EMPTY) {
            return new SliceImpl<>(List.of(), pageable, false);
        }

        Slice<DiscoveryCandidate> candidates = userRepository.searchCandidates(
                viewerId,
                criteria,
                pageable
        );
        if (candidates.isEmpty()) {
            return new SliceImpl<>(List.of(), pageable, candidates.hasNext());
        }

        Set<UUID> candidateIds = candidates.getContent().stream()
                .map(DiscoveryCandidate::userId)
                .collect(LinkedHashSet::new, Set::add, Set::addAll);
        Set<UUID> friendIds = friendshipRepository.findActiveFriendIds(
                viewerId,
                candidateIds
        );
        List<FriendRequestParticipants> pending = friendRequestRepository
                .findPendingParticipants(viewerId, candidateIds);
        Map<UUID, RelationshipContext> contexts = relationshipContexts(
                viewerId,
                candidateIds,
                friendIds,
                pending
        );
        List<DiscoveryResult> results = candidates.getContent().stream()
                .map(candidate -> result(candidate, contexts.get(
                        candidate.userId()
                )))
                .toList();
        return new SliceImpl<>(results, pageable, candidates.hasNext());
    }

    private void requireEligibleViewer(UUID viewerId) {
        boolean verified = userRepository.findById(viewerId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .isPresent();
        if (!verified || !userProfileRepository.existsById(viewerId)) {
            throw new UserDiscoveryException(
                    UserDiscoveryFailureReason.ACTOR_NOT_ELIGIBLE
            );
        }
    }

    private Map<UUID, RelationshipContext> relationshipContexts(
            UUID viewerId,
            Set<UUID> candidateIds,
            Set<UUID> friendIds,
            List<FriendRequestParticipants> pendingRequests
    ) {
        if (!candidateIds.containsAll(friendIds)) {
            throw new IllegalStateException(
                    "Friendship query returned an unexpected participant"
            );
        }
        Map<UUID, RelationshipContext> contexts = new HashMap<>();
        friendIds.forEach(friendId -> contexts.put(
                friendId,
                RelationshipContext.FRIEND
        ));
        for (FriendRequestParticipants request : pendingRequests) {
            UUID candidateId;
            RelationshipContext context;
            if (viewerId.equals(request.requesterId())) {
                candidateId = request.recipientId();
                context = RelationshipContext.OUTGOING_PENDING;
            } else if (viewerId.equals(request.recipientId())) {
                candidateId = request.requesterId();
                context = RelationshipContext.INCOMING_PENDING;
            } else {
                throw new IllegalStateException(
                        "Pending request does not involve the viewer"
                );
            }
            if (!candidateIds.contains(candidateId)
                    || contexts.putIfAbsent(candidateId, context) != null) {
                throw new IllegalStateException(
                        "Contradictory relationship data"
                );
            }
        }
        return contexts;
    }

    private DiscoveryResult result(
            DiscoveryCandidate candidate,
            RelationshipContext context
    ) {
        return new DiscoveryResult(
                candidate.userId(),
                candidate.username(),
                candidate.displayName(),
                candidate.avatarObjectKey(),
                context == null ? RelationshipContext.NONE : context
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
                    "User discovery requires a read-only "
                            + "REPEATABLE_READ transaction"
            );
        }
    }
}
