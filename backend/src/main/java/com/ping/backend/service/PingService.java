package com.ping.backend.service;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.UpdatePingCommand;
import com.ping.backend.validation.PublicPaginationValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class PingService {

    private static final int MIN_DURATION_MINUTES = 15;
    private static final int MAX_DURATION_MINUTES = 1440;
    private static final int MIN_CAPACITY = 2;
    private static final int MAX_CAPACITY = 50;
    private static final UUID VALIDATION_UUID = new UUID(0L, 1L);
    private static final Instant VALIDATION_NOW = Instant.EPOCH;
    private static final Instant VALIDATION_EXPIRES_AT =
            VALIDATION_NOW.plus(MIN_DURATION_MINUTES, ChronoUnit.MINUTES);

    private final PingTransactionService transactionService;
    private final PingOperationTime operationTime;

    public PingService(
            PingTransactionService transactionService,
            PingOperationTime operationTime
    ) {
        this.transactionService = transactionService;
        this.operationTime = operationTime;
    }

    @Transactional(propagation = Propagation.NEVER)
    public UUID createPing(UUID actorId, CreatePingCommand command) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(command, "command is required");

        String normalizedTitle = normalizeTitle(command.title());
        if (command.category() == null || command.audienceType() == null) {
            throw new PingException(PingFailureReason.INVALID_REQUEST);
        }
        String normalizedLocation = normalizeLocation(command.locationText());
        String normalizedNote = normalizeNote(command.note());
        validateDuration(command.durationMinutes());
        validateCapacity(command.maxParticipants());
        List<UUID> validatedRecipients = validateRecipients(
                actorId,
                command.audienceType(),
                command.recipientIds()
        );
        Instant normalizedStartsAt = command.startsAt() == null
                ? null
                : operationTime.normalizeTimestamp(command.startsAt());

        CreatePingCommand normalizedCommand = new CreatePingCommand(
                normalizedTitle,
                command.category(),
                normalizedLocation,
                normalizedNote,
                command.audienceType(),
                validatedRecipients,
                normalizedStartsAt,
                command.durationMinutes(),
                command.maxParticipants()
        );
        return transactionService.createPing(actorId, normalizedCommand);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void editPing(
            UUID actorId,
            UUID pingId,
            UpdatePingCommand command
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");
        Objects.requireNonNull(command, "command is required");

        if (!command.hasAnyField()) {
            throw new PingException(PingFailureReason.INVALID_REQUEST);
        }

        String normalizedLocation = command.locationProvided()
                ? normalizeLocation(command.locationText())
                : null;
        String normalizedNote = command.noteProvided()
                ? normalizeNote(command.note())
                : null;

        transactionService.editPing(
                actorId,
                pingId,
                UpdatePingCommand.of(
                        command.locationProvided(),
                        normalizedLocation,
                        command.noteProvided(),
                        normalizedNote
                )
        );
    }

    @Transactional(propagation = Propagation.NEVER)
    public void cancelPing(UUID actorId, UUID pingId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");

        transactionService.cancelPing(actorId, pingId);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void joinPing(UUID actorId, UUID pingId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");

        transactionService.joinPing(actorId, pingId);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void leavePing(UUID actorId, UUID pingId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(pingId, "pingId is required");

        transactionService.leavePing(actorId, pingId);
    }

    private static String normalizeTitle(String rawTitle) {
        if (rawTitle == null) {
            throw new PingException(PingFailureReason.INVALID_PING_TITLE);
        }
        try {
            return Ping.create(
                    VALIDATION_UUID,
                    VALIDATION_UUID,
                    rawTitle,
                    PingCategory.OTHER,
                    null,
                    null,
                    PingAudienceType.ALL_FRIENDS,
                    null,
                    VALIDATION_EXPIRES_AT,
                    null,
                    VALIDATION_NOW
            ).getTitle();
        } catch (IllegalArgumentException exception) {
            throw new PingException(PingFailureReason.INVALID_PING_TITLE, exception);
        }
    }

    private static String normalizeLocation(String rawLocation) {
        if (rawLocation == null) {
            return null;
        }
        try {
            return Ping.create(
                    VALIDATION_UUID,
                    VALIDATION_UUID,
                    "title",
                    PingCategory.OTHER,
                    rawLocation,
                    null,
                    PingAudienceType.ALL_FRIENDS,
                    null,
                    VALIDATION_EXPIRES_AT,
                    null,
                    VALIDATION_NOW
            ).getLocationText();
        } catch (IllegalArgumentException exception) {
            throw new PingException(PingFailureReason.INVALID_PING_LOCATION, exception);
        }
    }

    private static String normalizeNote(String rawNote) {
        if (rawNote == null) {
            return null;
        }
        try {
            return Ping.create(
                    VALIDATION_UUID,
                    VALIDATION_UUID,
                    "title",
                    PingCategory.OTHER,
                    null,
                    rawNote,
                    PingAudienceType.ALL_FRIENDS,
                    null,
                    VALIDATION_EXPIRES_AT,
                    null,
                    VALIDATION_NOW
            ).getNote();
        } catch (IllegalArgumentException exception) {
            throw new PingException(PingFailureReason.INVALID_PING_NOTE, exception);
        }
    }

    private static void validateDuration(Integer durationMinutes) {
        if (durationMinutes == null
                || durationMinutes < MIN_DURATION_MINUTES
                || durationMinutes > MAX_DURATION_MINUTES) {
            throw new PingException(PingFailureReason.INVALID_PING_DURATION);
        }
    }

    private static void validateCapacity(Integer maxParticipants) {
        if (maxParticipants != null
                && (maxParticipants < MIN_CAPACITY || maxParticipants > MAX_CAPACITY)) {
            throw new PingException(PingFailureReason.INVALID_PING_CAPACITY);
        }
    }

    private static List<UUID> validateRecipients(
            UUID actorId,
            PingAudienceType audienceType,
            List<UUID> recipientIds
    ) {
        if (audienceType == PingAudienceType.ALL_FRIENDS) {
            if (recipientIds != null) {
                throw new PingException(PingFailureReason.INVALID_REQUEST);
            }
            return null;
        }
        if (recipientIds == null
                || recipientIds.isEmpty()
                || recipientIds.size() > PublicPaginationValidator.MAXIMUM_SIZE) {
            throw new PingException(PingFailureReason.INVALID_PING_RECIPIENTS);
        }
        Set<UUID> unique = new LinkedHashSet<>();
        for (UUID recipientId : recipientIds) {
            if (recipientId == null
                    || actorId.equals(recipientId)
                    || !unique.add(recipientId)) {
                throw new PingException(PingFailureReason.INVALID_PING_RECIPIENTS);
            }
        }
        return List.copyOf(unique);
    }
}
