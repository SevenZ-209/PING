package com.ping.backend.service;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingParticipant;
import com.ping.backend.entity.PingParticipantStatus;
import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.LockedRecipientFriendship;
import com.ping.backend.repository.PingHeader;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingRecipientRepository;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.PingAudienceAuthorization;
import com.ping.backend.service.model.ProtectiveParticipationAssessment;
import com.ping.backend.service.model.ProtectiveParticipationStatus;
import com.ping.backend.service.model.UpdatePingCommand;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class PingTransactionService {

    private static final Duration SCHEDULE_PAST_TOLERANCE = Duration.ofSeconds(60);

    private final PingActorAuthorizationService actorAuthorizationService;
    private final PingAccessAuthorizationService accessAuthorizationService;
    private final PingParticipantRepository pingParticipantRepository;
    private final PingOperationTime operationTime;
    private final PingRepository pingRepository;
    private final PingRecipientRepository pingRecipientRepository;
    private final FriendshipRepository friendshipRepository;
    private final UserBlockRepository userBlockRepository;

    public PingTransactionService(
            PingActorAuthorizationService actorAuthorizationService,
            PingAccessAuthorizationService accessAuthorizationService,
            PingParticipantRepository pingParticipantRepository,
            PingOperationTime operationTime,
            PingRepository pingRepository,
            PingRecipientRepository pingRecipientRepository,
            FriendshipRepository friendshipRepository,
            UserBlockRepository userBlockRepository
    ) {
        this.actorAuthorizationService = actorAuthorizationService;
        this.accessAuthorizationService = accessAuthorizationService;
        this.pingParticipantRepository = pingParticipantRepository;
        this.operationTime = operationTime;
        this.pingRepository = pingRepository;
        this.pingRecipientRepository = pingRecipientRepository;
        this.friendshipRepository = friendshipRepository;
        this.userBlockRepository = userBlockRepository;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public UUID createPing(UUID actorId, CreatePingCommand command) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(command, "command is required");
        requireCompatibleCommandTransaction();

        actorAuthorizationService.requireSociallyEligibleActor(actorId);

        Map<UUID, UUID> pinnedRecipients = Map.of();
        if (command.audienceType() == PingAudienceType.SELECTED_FRIENDS) {
            pinnedRecipients = authorizeAndLockSelectedRecipients(
                    actorId,
                    command.recipientIds()
            );
        }

        Instant now = operationTime.captureNow();
        Instant startsAt = command.startsAt() == null
                ? null
                : operationTime.normalizeTimestamp(command.startsAt());
        Instant expiresAt = now
                .plus(Duration.ofMinutes(command.durationMinutes()))
                .truncatedTo(ChronoUnit.MICROS);

        validateScheduleAfterLock(startsAt, now, expiresAt);

        UUID pingId = UUID.randomUUID();
        Ping ping = Ping.create(
                pingId,
                actorId,
                command.title(),
                command.category(),
                command.locationText(),
                command.note(),
                command.audienceType(),
                startsAt,
                expiresAt,
                command.maxParticipants(),
                now
        );
        pingRepository.persist(ping);

        if (!pinnedRecipients.isEmpty()) {
            List<PingRecipient> recipients = new ArrayList<>(pinnedRecipients.size());
            for (Map.Entry<UUID, UUID> entry : pinnedRecipients.entrySet()) {
                recipients.add(PingRecipient.create(
                        pingId,
                        entry.getKey(),
                        entry.getValue(),
                        now
                ));
            }
            pingRecipientRepository.persistAll(recipients);
            pingRepository.flush();
            pingRecipientRepository.flush();
        } else {
            pingRepository.flush();
        }

        return pingId;
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void editPing(UUID actorId, UUID pingId, UpdatePingCommand command) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(command, "command is required");
        requireCompatibleCommandTransaction();

        if (!command.hasAnyField()) {
            throw new PingException(PingFailureReason.INVALID_REQUEST);
        }

        actorAuthorizationService.requireSociallyEligibleActor(actorId);

        PingHeader header = pingRepository.findScalarHeaderById(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);
        if (!actorId.equals(header.creatorId())) {
            throw pingNotAccessible();
        }

        Ping ping = pingRepository.findByIdForUpdate(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);

        actorAuthorizationService.requireSociallyEligibleActor(actorId);
        if (!actorId.equals(ping.getCreatorId())) {
            throw pingNotAccessible();
        }

        Instant now = operationTime.captureNow();
        if (now.isBefore(ping.getCreatedAt())) {
            throw new IllegalStateException(
                    "Operation time must not precede ping creation time"
            );
        }
        if (!ping.isEffectivelyActive(now)) {
            throw new PingException(PingFailureReason.PING_NOT_ACTIVE);
        }

        String desiredLocation = command.locationProvided()
                ? command.locationText()
                : ping.getLocationText();
        String desiredNote = command.noteProvided()
                ? command.note()
                : ping.getNote();

        if (ping.editDetails(desiredLocation, desiredNote, now)) {
            pingRepository.flush();
        }
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void cancelPing(UUID actorId, UUID pingId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");
        requireCompatibleCommandTransaction();

        actorAuthorizationService.requireExistingActor(actorId);

        PingHeader header = pingRepository.findScalarHeaderById(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);
        if (!actorId.equals(header.creatorId())) {
            throw pingNotAccessible();
        }

        Ping ping = pingRepository.findByIdForUpdate(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);

        actorAuthorizationService.requireExistingActor(actorId);
        if (!actorId.equals(ping.getCreatorId())) {
            throw pingNotAccessible();
        }

        Instant now = operationTime.captureNow();
        if (ping.getStatus() == PingStatus.CANCELLED) {
            return;
        }
        if (now.isBefore(ping.getCreatedAt())) {
            throw new IllegalArgumentException(
                    "Operation time must not precede ping creation time"
            );
        }
        if (!now.isBefore(ping.getExpiresAt())) {
            throw new PingException(PingFailureReason.PING_NOT_ACTIVE);
        }

        if (ping.cancel(now)) {
            pingRepository.flush();
        }
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void joinPing(UUID actorId, UUID pingId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");
        requireCompatibleCommandTransaction();

        actorAuthorizationService.requireSociallyEligibleActor(actorId);

        PingHeader header = pingRepository.findScalarHeaderById(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);
        if (actorId.equals(header.creatorId())) {
            throw new PingException(PingFailureReason.CREATOR_CANNOT_JOIN);
        }

        PingAudienceAuthorization candidate = accessAuthorizationService
                .authorizePreLockAudience(header, actorId)
                .orElseThrow(PingTransactionService::pingNotAccessible);
        UUID pinnedFriendshipId = candidate.candidateFriendshipId();

        Instant preliminaryNow = operationTime.captureNow();
        boolean preliminarilyTerminal = header.status() == PingStatus.CANCELLED
                || !preliminaryNow.isBefore(header.expiresAt());
        if (preliminarilyTerminal
                && !accessAuthorizationService.hasValidJoinedParticipation(pingId, actorId)) {
            throw pingNotAccessible();
        }

        Ping ping = pingRepository.findByIdForUpdate(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);

        boolean relationshipAuthorized = accessAuthorizationService
                .lockAndAuthorizeJoinRelationship(
                        header,
                        actorId,
                        pinnedFriendshipId
                );
        actorAuthorizationService.requireSociallyEligibleActor(actorId);
        if (!relationshipAuthorized) {
            throw pingNotAccessible();
        }

        Instant now = operationTime.captureNow();
        if (now.isBefore(ping.getCreatedAt())) {
            throw new IllegalStateException(
                    "Operation time must not precede ping creation time"
            );
        }

        PingParticipant existing = pingParticipantRepository
                .findManagedByPingIdAndUserId(pingId, actorId)
                .orElse(null);
        boolean validJoined = existing != null
                && existing.getStatus() == PingParticipantStatus.JOINED
                && pinnedFriendshipId.equals(existing.getFriendshipId());

        if (!ping.isEffectivelyActive(now)) {
            throw validJoined
                    ? new PingException(PingFailureReason.PING_NOT_ACTIVE)
                    : pingNotAccessible();
        }

        if (validJoined) {
            return;
        }

        if (existing != null
                && existing.getStatus() == PingParticipantStatus.JOINED
                && header.audienceType() == PingAudienceType.SELECTED_FRIENDS) {
            throw pingNotAccessible();
        }

        if (ping.getMaxParticipants() != null) {
            long occupiedSeats = 1L + pingParticipantRepository
                    .countAuthoritativeOccupiedFriendSeats(pingId);
            if (occupiedSeats >= ping.getMaxParticipants()) {
                throw new PingException(PingFailureReason.PING_FULL);
            }
        }

        if (existing == null) {
            pingParticipantRepository.persist(PingParticipant.join(
                    UUID.randomUUID(),
                    pingId,
                    actorId,
                    pinnedFriendshipId,
                    now
            ));
        } else {
            existing.rejoin(pinnedFriendshipId, now);
        }
        pingParticipantRepository.flush();
    }

    @Transactional(
            propagation = Propagation.REQUIRED,
            isolation = Isolation.READ_COMMITTED
    )
    public void leavePing(UUID actorId, UUID pingId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");
        requireCompatibleCommandTransaction();

        actorAuthorizationService.requireExistingActor(actorId);

        PingHeader header = pingRepository.findScalarHeaderById(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);
        if (actorId.equals(header.creatorId())) {
            throw new PingException(PingFailureReason.CREATOR_CANNOT_LEAVE);
        }

        ProtectiveParticipationAssessment preliminary = accessAuthorizationService
                .assessProtectiveParticipation(pingId, header.creatorId(), actorId);
        if (!preliminary.isValidForProtectiveLeave()) {
            throw pingNotAccessible();
        }
        Instant preliminaryNow = operationTime.captureNow();
        boolean preliminarilyTerminal = header.status() == PingStatus.CANCELLED
                || !preliminaryNow.isBefore(header.expiresAt());
        if (preliminarilyTerminal
                && preliminary.status() != ProtectiveParticipationStatus.VALID_JOINED) {
            throw pingNotAccessible();
        }

        Ping ping = pingRepository.findByIdForUpdate(pingId)
                .orElseThrow(PingTransactionService::pingNotAccessible);

        ProtectiveParticipationAssessment fresh = accessAuthorizationService
                .lockAndRevalidateProtectiveParticipation(
                        pingId,
                        header.creatorId(),
                        actorId,
                        preliminary.pinnedFriendshipId()
                );
        actorAuthorizationService.requireExistingActor(actorId);
        if (!fresh.isValidForProtectiveLeave()
                || !preliminary.participantId().equals(fresh.participantId())
                || !preliminary.pinnedFriendshipId().equals(fresh.pinnedFriendshipId())) {
            throw pingNotAccessible();
        }

        Instant now = operationTime.captureNow();
        if (now.isBefore(ping.getCreatedAt())) {
            throw new IllegalStateException(
                    "Operation time must not precede ping creation time"
            );
        }

        PingParticipant participant = pingParticipantRepository
                .findManagedByPingIdAndUserId(pingId, actorId)
                .orElseThrow(PingTransactionService::pingNotAccessible);
        if (!fresh.participantId().equals(participant.getId())
                || !fresh.pinnedFriendshipId().equals(participant.getFriendshipId())) {
            throw pingNotAccessible();
        }

        if (!ping.isEffectivelyActive(now)) {
            throw participant.getStatus() == PingParticipantStatus.JOINED
                    ? new PingException(PingFailureReason.PING_NOT_ACTIVE)
                    : pingNotAccessible();
        }

        if (participant.leave(now)) {
            pingParticipantRepository.flush();
        }
    }

    private Map<UUID, UUID> authorizeAndLockSelectedRecipients(
            UUID actorId,
            List<UUID> recipientIds
    ) {
        if (recipientIds == null || recipientIds.isEmpty()) {
            throw new PingException(PingFailureReason.INVALID_PING_RECIPIENTS);
        }

        Map<UUID, UUID> expectedByPartner = new LinkedHashMap<>();
        Set<UUID> seenCandidates = new LinkedHashSet<>();
        for (UUID recipientId : recipientIds) {
            if (recipientId == null || actorId.equals(recipientId)) {
                throw new PingException(PingFailureReason.INVALID_PING_RECIPIENTS);
            }
            if (!actorAuthorizationService.isSociallyEligible(recipientId)
                    || userBlockRepository.existsEitherDirection(actorId, recipientId)) {
                throw new PingException(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE);
            }
            UUID friendshipId = friendshipRepository
                    .findActiveFriendshipIdByPair(UserPair.of(actorId, recipientId))
                    .orElseThrow(PingTransactionService::recipientsUnavailable);
            if (!seenCandidates.add(friendshipId)) {
                throw recipientsUnavailable();
            }
            expectedByPartner.put(recipientId, friendshipId);
        }

        List<LockedRecipientFriendship> lockedRows = friendshipRepository
                .lockActiveFriendshipsForShareOrdered(actorId, expectedByPartner.values());
        validateLockedMapping(expectedByPartner, lockedRows);

        actorAuthorizationService.requireSociallyEligibleActor(actorId);
        for (UUID recipientId : expectedByPartner.keySet()) {
            if (!actorAuthorizationService.isSociallyEligible(recipientId)
                    || userBlockRepository.existsEitherDirection(actorId, recipientId)) {
                throw recipientsUnavailable();
            }
        }

        return expectedByPartner;
    }

    private static void validateLockedMapping(
            Map<UUID, UUID> expectedByPartner,
            List<LockedRecipientFriendship> lockedRows
    ) {
        if (lockedRows.size() != expectedByPartner.size()) {
            throw recipientsUnavailable();
        }
        Map<UUID, UUID> lockedByPartner = new LinkedHashMap<>();
        for (LockedRecipientFriendship locked : lockedRows) {
            if (locked == null
                    || locked.partnerId() == null
                    || locked.friendshipId() == null
                    || lockedByPartner.put(locked.partnerId(), locked.friendshipId()) != null) {
                throw recipientsUnavailable();
            }
        }
        for (Map.Entry<UUID, UUID> entry : expectedByPartner.entrySet()) {
            if (!Objects.equals(entry.getValue(), lockedByPartner.get(entry.getKey()))) {
                throw recipientsUnavailable();
            }
        }
    }

    private static void validateScheduleAfterLock(
            Instant startsAt,
            Instant createdAt,
            Instant expiresAt
    ) {
        if (startsAt == null) {
            return;
        }
        Instant minStartsAt = createdAt.minus(SCHEDULE_PAST_TOLERANCE);
        if (startsAt.isBefore(minStartsAt) || startsAt.isAfter(expiresAt)) {
            throw new PingException(PingFailureReason.INVALID_PING_SCHEDULE);
        }
    }

    private static void requireCompatibleCommandTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "Ping commands require an active transaction"
            );
        }
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException(
                    "Ping commands require a writable READ_COMMITTED transaction"
            );
        }
        Integer isolation = TransactionSynchronizationManager
                .getCurrentTransactionIsolationLevel();
        if (!Objects.equals(isolation, TransactionDefinition.ISOLATION_READ_COMMITTED)) {
            throw new IllegalTransactionStateException(
                    "Ping commands require READ_COMMITTED isolation"
            );
        }
    }

    private static PingException pingNotAccessible() {
        return new PingException(PingFailureReason.PING_NOT_ACCESSIBLE);
    }

    private static PingException recipientsUnavailable() {
        return new PingException(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE);
    }
}
