package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingParticipantStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.PingHeader;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingParticipantState;
import com.ping.backend.repository.PingRecipientRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.PingAudienceAuthorization;
import com.ping.backend.service.model.ProtectiveParticipationAssessment;
import com.ping.backend.service.model.ProtectiveParticipationStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class PingAccessAuthorizationService {

    private final PingActorAuthorizationService actorAuthorizationService;
    private final PingRecipientRepository pingRecipientRepository;
    private final PingParticipantRepository pingParticipantRepository;
    private final FriendshipRepository friendshipRepository;
    private final UserBlockRepository userBlockRepository;

    public PingAccessAuthorizationService(
            PingActorAuthorizationService actorAuthorizationService,
            PingRecipientRepository pingRecipientRepository,
            PingParticipantRepository pingParticipantRepository,
            FriendshipRepository friendshipRepository,
            UserBlockRepository userBlockRepository
    ) {
        this.actorAuthorizationService = actorAuthorizationService;
        this.pingRecipientRepository = pingRecipientRepository;
        this.pingParticipantRepository = pingParticipantRepository;
        this.friendshipRepository = friendshipRepository;
        this.userBlockRepository = userBlockRepository;
    }

    public Optional<PingAudienceAuthorization> authorizePreLockAudience(
            PingHeader ping,
            UUID actorId
    ) {
        Objects.requireNonNull(ping, "ping is required");
        Objects.requireNonNull(actorId, "actorId is required");

        if (actorId.equals(ping.creatorId())) {
            return Optional.of(PingAudienceAuthorization.creator(
                    ping.pingId(),
                    ping.creatorId(),
                    ping.audienceType()
            ));
        }

        if (!actorAuthorizationService.isHostSociallyEligible(ping.creatorId())) {
            return Optional.empty();
        }

        return resolveCandidateRelationshipGeneration(
                ping.pingId(),
                ping.creatorId(),
                actorId,
                ping.audienceType()
        ).map(candidateFriendshipId -> PingAudienceAuthorization.friend(
                ping.pingId(),
                ping.creatorId(),
                ping.audienceType(),
                candidateFriendshipId
        ));
    }

    public Optional<UUID> resolveCandidateRelationshipGeneration(
            UUID pingId,
            UUID creatorId,
            UUID actorId,
            PingAudienceType audienceType
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(audienceType, "audienceType is required");

        if (actorId.equals(creatorId)) {
            return Optional.empty();
        }

        if (userBlockRepository.existsEitherDirection(creatorId, actorId)) {
            return Optional.empty();
        }

        return switch (audienceType) {
            case ALL_FRIENDS -> friendshipRepository.findActiveFriendshipIdByPair(
                    UserPair.of(creatorId, actorId)
            );
            case SELECTED_FRIENDS -> resolveSelectedInvitationGeneration(
                    pingId,
                    creatorId,
                    actorId
            );
        };
    }

    public boolean isPinnedRelationshipActiveAndUnblocked(
            UUID creatorId,
            UUID participantUserId,
            UUID pinnedFriendshipId
    ) {
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(participantUserId, "participantUserId is required");
        Objects.requireNonNull(pinnedFriendshipId, "pinnedFriendshipId is required");

        if (creatorId.equals(participantUserId)) {
            return false;
        }
        if (userBlockRepository.existsEitherDirection(creatorId, participantUserId)) {
            return false;
        }

        return friendshipRepository
                .findActiveFriendshipIdByPair(UserPair.of(creatorId, participantUserId))
                .filter(pinnedFriendshipId::equals)
                .isPresent();
    }

    public Optional<PingParticipantState> getRawParticipationState(
            UUID pingId,
            UUID actorId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(actorId, "actorId is required");
        return pingParticipantRepository.findRawParticipationState(pingId, actorId);
    }

    public boolean hasValidJoinedParticipation(UUID pingId, UUID actorId) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(actorId, "actorId is required");
        return pingParticipantRepository.existsValidJoinedParticipation(pingId, actorId);
    }

    public ProtectiveParticipationAssessment assessProtectiveParticipation(
            UUID pingId,
            UUID creatorId,
            UUID actorId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(actorId, "actorId is required");

        actorAuthorizationService.requireExistingActor(actorId);
        if (actorId.equals(creatorId)) {
            return missingParticipation();
        }

        PingParticipantState raw = pingParticipantRepository
                .findRawParticipationState(pingId, actorId)
                .orElse(null);
        if (raw == null) {
            return missingParticipation();
        }

        if (!pingParticipantRepository.existsValidParticipationForProtectiveLeave(
                pingId,
                actorId
        )) {
            return revokedParticipation(raw.participantId(), raw.friendshipId());
        }

        return activeProtectiveParticipation(
                raw.status(),
                raw.participantId(),
                raw.friendshipId()
        );
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockAndVerifyPinnedGeneration(
            UUID creatorId,
            UUID participantUserId,
            UUID pinnedFriendshipId
    ) {
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(participantUserId, "participantUserId is required");
        Objects.requireNonNull(pinnedFriendshipId, "pinnedFriendshipId is required");

        return doLockAndVerifyPinnedGeneration(
                creatorId,
                participantUserId,
                pinnedFriendshipId
        );
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockAndAuthorizeJoinRelationship(
            PingHeader ping,
            UUID actorId,
            UUID pinnedFriendshipId
    ) {
        Objects.requireNonNull(ping, "ping is required");
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pinnedFriendshipId, "pinnedFriendshipId is required");

        if (actorId.equals(ping.creatorId())) {
            return false;
        }
        if (!doLockAndVerifyPinnedGeneration(
                ping.creatorId(),
                actorId,
                pinnedFriendshipId
        )) {
            return false;
        }
        if (!actorAuthorizationService.isHostSociallyEligible(ping.creatorId())) {
            return false;
        }
        if (ping.audienceType() == PingAudienceType.SELECTED_FRIENDS) {
            return pingRecipientRepository
                    .findRawFriendshipIdByPingIdAndRecipientId(ping.pingId(), actorId)
                    .filter(pinnedFriendshipId::equals)
                    .isPresent();
        }
        return true;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ProtectiveParticipationAssessment lockAndRevalidateProtectiveParticipation(
            UUID pingId,
            UUID creatorId,
            UUID actorId,
            UUID pinnedFriendshipId
    ) {
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pinnedFriendshipId, "pinnedFriendshipId is required");

        actorAuthorizationService.requireExistingActor(actorId);
        if (actorId.equals(creatorId)) {
            return missingParticipation();
        }

        PingParticipantState freshState = pingParticipantRepository
                .findRawParticipationState(pingId, actorId)
                .orElse(null);
        if (freshState == null) {
            return missingParticipation();
        }
        if (!pinnedFriendshipId.equals(freshState.friendshipId())) {
            return revokedParticipation(freshState.participantId(), pinnedFriendshipId);
        }
        if (!doLockAndVerifyPinnedGeneration(creatorId, actorId, pinnedFriendshipId)) {
            return revokedParticipation(freshState.participantId(), pinnedFriendshipId);
        }

        return activeProtectiveParticipation(
                freshState.status(),
                freshState.participantId(),
                pinnedFriendshipId
        );
    }

    private Optional<UUID> resolveSelectedInvitationGeneration(
            UUID pingId,
            UUID creatorId,
            UUID actorId
    ) {
        Optional<UUID> pinnedFriendshipId = pingRecipientRepository
                .findRawFriendshipIdByPingIdAndRecipientId(pingId, actorId);
        if (pinnedFriendshipId.isEmpty()
                || !pingRecipientRepository.existsValidInvitation(pingId, creatorId, actorId)) {
            return Optional.empty();
        }
        return pinnedFriendshipId;
    }

    private boolean doLockAndVerifyPinnedGeneration(
            UUID creatorId,
            UUID participantUserId,
            UUID pinnedFriendshipId
    ) {
        if (creatorId.equals(participantUserId)) {
            return false;
        }
        UserPair pair = UserPair.of(creatorId, participantUserId);
        Optional<UUID> lockedId = friendshipRepository.lockActiveOwnedFriendshipIdForShare(
                pinnedFriendshipId,
                pair
        );
        if (lockedId.isEmpty()) {
            return false;
        }
        return !userBlockRepository.existsEitherDirection(creatorId, participantUserId);
    }

    private static ProtectiveParticipationAssessment missingParticipation() {
        return new ProtectiveParticipationAssessment(
                ProtectiveParticipationStatus.MISSING,
                null,
                null
        );
    }

    private static ProtectiveParticipationAssessment revokedParticipation(
            UUID participantId,
            UUID friendshipId
    ) {
        return new ProtectiveParticipationAssessment(
                ProtectiveParticipationStatus.REVOKED,
                participantId,
                friendshipId
        );
    }

    private static ProtectiveParticipationAssessment activeProtectiveParticipation(
            PingParticipantStatus status,
            UUID participantId,
            UUID friendshipId
    ) {
        ProtectiveParticipationStatus resolved = status == PingParticipantStatus.JOINED
                ? ProtectiveParticipationStatus.VALID_JOINED
                : ProtectiveParticipationStatus.VALID_LEFT;
        return new ProtectiveParticipationAssessment(resolved, participantId, friendshipId);
    }
}
