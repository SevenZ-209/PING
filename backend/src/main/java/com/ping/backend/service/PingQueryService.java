package com.ping.backend.service;

import com.ping.backend.entity.PingEffectiveStatus;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.PingDetailCandidate;
import com.ping.backend.repository.PingFeedCandidate;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingParticipationSummary;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.PingDetail;
import com.ping.backend.service.model.PingFeedItem;
import com.ping.backend.service.model.PingParticipantsPage;
import com.ping.backend.service.model.PingUserSummary;
import com.ping.backend.validation.PublicPaginationValidator;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class PingQueryService {

    private final PingActorAuthorizationService actorAuthorizationService;
    private final PingOperationTime operationTime;
    private final PingRepository pingRepository;
    private final PingParticipantRepository pingParticipantRepository;
    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;

    public PingQueryService(
            PingActorAuthorizationService actorAuthorizationService,
            PingOperationTime operationTime,
            PingRepository pingRepository,
            PingParticipantRepository pingParticipantRepository,
            UserRepository userRepository,
            UserProfileRepository userProfileRepository
    ) {
        this.actorAuthorizationService = actorAuthorizationService;
        this.operationTime = operationTime;
        this.pingRepository = pingRepository;
        this.pingParticipantRepository = pingParticipantRepository;
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public Slice<PingFeedItem> getActiveFeed(
            UUID viewerId,
            Pageable pageable
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        validatePageable(pageable);
        requireCompatibleReadTransaction();
        actorAuthorizationService.requireSociallyEligibleActor(viewerId);

        Instant now = operationTime.captureNow();
        Slice<PingFeedCandidate> candidates = pingRepository.findAuthorizedActiveFeed(
                viewerId,
                now,
                pageable
        );
        if (candidates.isEmpty()) {
            return new SliceImpl<>(List.of(), pageable, candidates.hasNext());
        }

        List<PingFeedCandidate> content = candidates.getContent();
        List<UUID> pingIds = content.stream()
                .map(PingFeedCandidate::pingId)
                .toList();
        List<UUID> creatorIds = content.stream()
                .map(PingFeedCandidate::creatorId)
                .distinct()
                .toList();

        Map<UUID, PingParticipationSummary> summariesByPingId = participationSummariesByPingId(
                pingIds,
                viewerId
        );
        Map<UUID, PingUserSummary> creatorsById = loadUserSummariesById(creatorIds);

        List<PingFeedItem> items = new ArrayList<>(content.size());
        for (PingFeedCandidate candidate : content) {
            PingParticipationSummary summary = requireParticipationSummary(
                    candidate.pingId(),
                    summariesByPingId
            );
            PingUserSummary creator = requireUserSummary(
                    candidate.creatorId(),
                    creatorsById
            );
            boolean canJoin = deriveCanJoin(
                    true,
                    candidate.creatorId(),
                    viewerId,
                    candidate.maxParticipants(),
                    summary
            );
            items.add(new PingFeedItem(
                    candidate.pingId(),
                    creator,
                    candidate.title(),
                    candidate.category(),
                    candidate.locationText(),
                    candidate.audienceType(),
                    candidate.startsAt(),
                    candidate.expiresAt(),
                    candidate.createdAt(),
                    candidate.maxParticipants(),
                    1L + summary.visibleJoinerCount(),
                    summary.joinedByViewer(),
                    canJoin
            ));
        }
        return new SliceImpl<>(items, pageable, candidates.hasNext());
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public PingDetail getPingDetail(
            UUID viewerId,
            UUID pingId
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(pingId, "pingId is required");
        requireCompatibleReadTransaction();
        actorAuthorizationService.requireSociallyEligibleActor(viewerId);

        Instant now = operationTime.captureNow();
        PingDetailCandidate candidate = pingRepository.findAuthorizedDetail(
                pingId,
                viewerId,
                now
        ).orElseThrow(PingQueryService::pingNotAccessible);

        Map<UUID, PingParticipationSummary> summariesByPingId = participationSummariesByPingId(
                List.of(pingId),
                viewerId
        );
        PingParticipationSummary summary = requireParticipationSummary(
                pingId,
                summariesByPingId
        );
        Map<UUID, PingUserSummary> creatorsById = loadUserSummariesById(
                List.of(candidate.creatorId())
        );
        PingUserSummary creator = requireUserSummary(
                candidate.creatorId(),
                creatorsById
        );

        PingEffectiveStatus effectiveStatus = deriveEffectiveStatus(candidate, now);
        boolean effectivelyActiveForJoin = effectiveStatus == PingEffectiveStatus.ACTIVE
                && !now.isBefore(candidate.createdAt());
        boolean canJoin = deriveCanJoin(
                effectivelyActiveForJoin,
                candidate.creatorId(),
                viewerId,
                candidate.maxParticipants(),
                summary
        );

        return new PingDetail(
                candidate.pingId(),
                creator,
                candidate.title(),
                candidate.category(),
                candidate.locationText(),
                candidate.note(),
                candidate.audienceType(),
                effectiveStatus,
                candidate.startsAt(),
                candidate.expiresAt(),
                candidate.cancelledAt(),
                candidate.createdAt(),
                candidate.updatedAt(),
                candidate.maxParticipants(),
                1L + summary.visibleJoinerCount(),
                summary.joinedByViewer(),
                canJoin
        );
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public PingParticipantsPage getParticipants(
            UUID viewerId,
            UUID pingId,
            Pageable pageable
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(pingId, "pingId is required");
        validatePageable(pageable);
        requireCompatibleReadTransaction();
        actorAuthorizationService.requireSociallyEligibleActor(viewerId);

        Instant now = operationTime.captureNow();
        PingDetailCandidate authorizedPing = pingRepository.findAuthorizedDetail(
                pingId,
                viewerId,
                now
        ).orElseThrow(PingQueryService::pingNotAccessible);

        long visibleJoinerCount = pingParticipantRepository.countVisibleJoiners(
                pingId,
                viewerId
        );
        Slice<UUID> joinerIds = pingParticipantRepository.findVisibleJoinerUserIds(
                pingId,
                viewerId,
                pageable
        );

        Set<UUID> userIdsToLoad = new LinkedHashSet<>();
        userIdsToLoad.add(authorizedPing.creatorId());
        userIdsToLoad.addAll(joinerIds.getContent());

        Map<UUID, PingUserSummary> summariesById = loadUserSummariesById(userIdsToLoad);
        PingUserSummary creator = requireUserSummary(
                authorizedPing.creatorId(),
                summariesById
        );
        List<PingUserSummary> participants = joinerIds.getContent().stream()
                .map(joinerId -> requireUserSummary(joinerId, summariesById))
                .toList();

        return new PingParticipantsPage(
                pingId,
                creator,
                1L + visibleJoinerCount,
                new SliceImpl<>(participants, pageable, joinerIds.hasNext())
        );
    }

    private Map<UUID, PingParticipationSummary> participationSummariesByPingId(
            Collection<UUID> pingIds,
            UUID viewerId
    ) {
        return pingParticipantRepository.findParticipationSummaries(pingIds, viewerId)
                .stream()
                .collect(Collectors.toMap(
                        PingParticipationSummary::pingId,
                        Function.identity()
                ));
    }

    private Map<UUID, PingUserSummary> loadUserSummariesById(Collection<UUID> userIds) {
        List<UUID> distinctIds = userIds.stream().distinct().toList();
        if (distinctIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, User> users = userRepository.findAllById(distinctIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        Map<UUID, UserProfile> profiles = userProfileRepository.findAllById(distinctIds).stream()
                .collect(Collectors.toMap(UserProfile::getUserId, Function.identity()));

        Map<UUID, PingUserSummary> result = new java.util.LinkedHashMap<>(distinctIds.size());
        for (UUID userId : distinctIds) {
            User user = users.get(userId);
            if (user == null) {
                throw new IllegalStateException("Expected user missing in snapshot: " + userId);
            }
            UserProfile profile = profiles.get(userId);
            if (profile == null) {
                throw new IllegalStateException("Expected user profile missing in snapshot: " + userId);
            }
            result.put(userId, new PingUserSummary(
                    userId,
                    profile.getUsername(),
                    user.getDisplayName()
            ));
        }
        return result;
    }

    private static PingParticipationSummary requireParticipationSummary(
            UUID pingId,
            Map<UUID, PingParticipationSummary> summariesByPingId
    ) {
        PingParticipationSummary summary = summariesByPingId.get(pingId);
        if (summary == null) {
            throw new IllegalStateException("Expected participation summary missing for Ping: " + pingId);
        }
        return summary;
    }

    private static PingUserSummary requireUserSummary(
            UUID userId,
            Map<UUID, PingUserSummary> summariesById
    ) {
        PingUserSummary summary = summariesById.get(userId);
        if (summary == null) {
            throw new IllegalStateException("Expected user summary missing in snapshot: " + userId);
        }
        return summary;
    }

    private static PingEffectiveStatus deriveEffectiveStatus(
            PingDetailCandidate candidate,
            Instant now
    ) {
        if (candidate.status() == PingStatus.CANCELLED) {
            return PingEffectiveStatus.CANCELLED;
        }
        if (!now.isBefore(candidate.expiresAt())) {
            return PingEffectiveStatus.EXPIRED;
        }
        return PingEffectiveStatus.ACTIVE;
    }

    private static boolean deriveCanJoin(
            boolean effectivelyActiveForJoin,
            UUID creatorId,
            UUID viewerId,
            Integer maxParticipants,
            PingParticipationSummary summary
    ) {
        if (!effectivelyActiveForJoin || creatorId.equals(viewerId) || summary.joinedByViewer()) {
            return false;
        }
        if (maxParticipants == null) {
            return true;
        }
        return (1L + summary.authoritativeOccupiedFriendSeats()) < maxParticipants;
    }

    private static void requireCompatibleReadTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "Ping queries require an active transaction"
            );
        }
        if (!TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException(
                    "Ping queries require a read-only REPEATABLE_READ transaction"
            );
        }
        Integer isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
        if (!Objects.equals(isolation, TransactionDefinition.ISOLATION_REPEATABLE_READ)) {
            throw new IllegalTransactionStateException(
                    "Ping queries require REPEATABLE_READ isolation"
            );
        }
    }

    private static void validatePageable(Pageable pageable) {
        Objects.requireNonNull(pageable, "pageable is required");
        if (pageable.isUnpaged()) {
            throw new IllegalArgumentException("pageable must be paged");
        }
        if (pageable.getSort().isSorted()) {
            throw new IllegalArgumentException("pageable sort is not supported");
        }
        int pageSize = pageable.getPageSize();
        if (pageSize <= 0 || pageSize > PublicPaginationValidator.MAXIMUM_SIZE) {
            throw new IllegalArgumentException(
                    "pageable size must be between 1 and " + PublicPaginationValidator.MAXIMUM_SIZE
            );
        }
        long offset = pageable.getOffset();
        if (offset < 0 || offset > PublicPaginationValidator.MAXIMUM_OFFSET) {
            throw new IllegalArgumentException(
                    "pageable offset must be between 0 and " + PublicPaginationValidator.MAXIMUM_OFFSET
            );
        }
    }

    private static PingException pingNotAccessible() {
        return new PingException(PingFailureReason.PING_NOT_ACCESSIBLE);
    }
}
