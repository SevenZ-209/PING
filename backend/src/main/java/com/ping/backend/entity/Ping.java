package com.ping.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "pings")
public class Ping {

    private static final int TITLE_MAX_CODE_POINTS = 80;
    private static final int LOCATION_MAX_CODE_POINTS = 100;
    private static final int NOTE_MAX_CODE_POINTS = 200;
    private static final int MIN_CAPACITY = 2;
    private static final int MAX_CAPACITY = 50;
    private static final Duration MIN_LIFETIME = Duration.ofMinutes(15);
    private static final Duration MAX_LIFETIME = Duration.ofHours(24);
    private static final Duration SCHEDULE_PAST_TOLERANCE = Duration.ofSeconds(60);

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "creator_id", nullable = false, updatable = false)
    private UUID creatorId;

    @Column(
            name = "title",
            nullable = false,
            updatable = false,
            length = TITLE_MAX_CODE_POINTS
    )
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "category",
            nullable = false,
            updatable = false,
            length = 30
    )
    private PingCategory category;

    @Column(name = "location_text", length = LOCATION_MAX_CODE_POINTS)
    private String locationText;

    @Column(name = "note", length = NOTE_MAX_CODE_POINTS)
    private String note;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "audience_type",
            nullable = false,
            updatable = false,
            length = 20
    )
    private PingAudienceType audienceType;

    @Column(name = "starts_at", updatable = false)
    private Instant startsAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "max_participants", updatable = false)
    private Integer maxParticipants;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private PingStatus status;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Ping() {
    }

    private Ping(
            UUID id,
            UUID creatorId,
            String title,
            PingCategory category,
            String locationText,
            String note,
            PingAudienceType audienceType,
            Instant startsAt,
            Instant expiresAt,
            Integer maxParticipants,
            Instant now
    ) {
        this.id = id;
        this.creatorId = creatorId;
        this.title = title;
        this.category = category;
        this.locationText = locationText;
        this.note = note;
        this.audienceType = audienceType;
        this.startsAt = startsAt;
        this.expiresAt = expiresAt;
        this.maxParticipants = maxParticipants;
        this.status = PingStatus.ACTIVE;
        this.cancelledAt = null;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static Ping create(
            UUID id,
            UUID creatorId,
            String title,
            PingCategory category,
            String locationText,
            String note,
            PingAudienceType audienceType,
            Instant startsAt,
            Instant expiresAt,
            Integer maxParticipants,
            Instant now
    ) {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(creatorId, "creatorId is required");
        Objects.requireNonNull(title, "title is required");
        Objects.requireNonNull(category, "category is required");
        Objects.requireNonNull(audienceType, "audienceType is required");
        Objects.requireNonNull(expiresAt, "expiresAt is required");
        Objects.requireNonNull(now, "now is required");

        String normalizedTitle = normalizeRequiredText(
                title,
                TITLE_MAX_CODE_POINTS,
                "title"
        );
        String normalizedLocation = normalizeOptionalText(
                locationText,
                LOCATION_MAX_CODE_POINTS,
                "locationText"
        );
        String normalizedNote = normalizeOptionalText(
                note,
                NOTE_MAX_CODE_POINTS,
                "note"
        );
        validateLifetime(now, expiresAt);
        validateSchedule(startsAt, now, expiresAt);
        validateCapacity(maxParticipants);

        return new Ping(
                id,
                creatorId,
                normalizedTitle,
                category,
                normalizedLocation,
                normalizedNote,
                audienceType,
                startsAt,
                expiresAt,
                maxParticipants,
                now
        );
    }

    public UUID getId() {
        return id;
    }

    public UUID getCreatorId() {
        return creatorId;
    }

    public String getTitle() {
        return title;
    }

    public PingCategory getCategory() {
        return category;
    }

    public String getLocationText() {
        return locationText;
    }

    public String getNote() {
        return note;
    }

    public PingAudienceType getAudienceType() {
        return audienceType;
    }

    public Instant getStartsAt() {
        return startsAt;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Integer getMaxParticipants() {
        return maxParticipants;
    }

    public PingStatus getStatus() {
        return status;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public PingEffectiveStatus effectiveStatus(Instant now) {
        Objects.requireNonNull(now, "now is required");
        if (status == PingStatus.CANCELLED) {
            return PingEffectiveStatus.CANCELLED;
        }
        return now.isBefore(expiresAt)
                ? PingEffectiveStatus.ACTIVE
                : PingEffectiveStatus.EXPIRED;
    }

    public boolean isEffectivelyActive(Instant now) {
        Objects.requireNonNull(now, "now is required");
        return status == PingStatus.ACTIVE
                && !now.isBefore(createdAt)
                && now.isBefore(expiresAt);
    }

    public boolean editDetails(
            String newLocationText,
            String newNote,
            Instant now
    ) {
        Objects.requireNonNull(now, "now is required");

        if (status != PingStatus.ACTIVE) {
            throw new IllegalStateException("Cannot edit a cancelled ping");
        }
        if (!now.isBefore(expiresAt)) {
            throw new IllegalStateException("Cannot edit an expired ping");
        }
        if (now.isBefore(createdAt)) {
            throw new IllegalArgumentException(
                    "now must not be before createdAt"
            );
        }

        String normalizedLocation = normalizeOptionalText(
                newLocationText,
                LOCATION_MAX_CODE_POINTS,
                "locationText"
        );
        String normalizedNote = normalizeOptionalText(
                newNote,
                NOTE_MAX_CODE_POINTS,
                "note"
        );

        if (Objects.equals(this.locationText, normalizedLocation)
                && Objects.equals(this.note, normalizedNote)) {
            return false;
        }

        if (now.isBefore(this.updatedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before updatedAt"
            );
        }

        this.locationText = normalizedLocation;
        this.note = normalizedNote;
        this.updatedAt = now;
        return true;
    }

    public boolean cancel(Instant now) {
        Objects.requireNonNull(now, "now is required");

        if (status == PingStatus.CANCELLED) {
            return false;
        }
        if (now.isBefore(createdAt)) {
            throw new IllegalArgumentException(
                    "now must not be before createdAt"
            );
        }
        if (!now.isBefore(expiresAt)) {
            throw new IllegalStateException("Cannot cancel an expired ping");
        }
        if (now.isBefore(updatedAt)) {
            throw new IllegalArgumentException(
                    "now must not be before updatedAt"
            );
        }

        this.status = PingStatus.CANCELLED;
        this.cancelledAt = now;
        this.updatedAt = now;
        return true;
    }

    private static void validateLifetime(Instant createdAt, Instant expiresAt) {
        Instant minExpiresAt = createdAt.plus(MIN_LIFETIME);
        Instant maxExpiresAt = createdAt.plus(MAX_LIFETIME);
        if (expiresAt.isBefore(minExpiresAt) || expiresAt.isAfter(maxExpiresAt)) {
            throw new IllegalArgumentException(
                    "expiresAt must be between 15 minutes and 24 hours after createdAt"
            );
        }
    }

    private static void validateSchedule(
            Instant startsAt,
            Instant createdAt,
            Instant expiresAt
    ) {
        if (startsAt == null) {
            return;
        }
        Instant minStartsAt = createdAt.minus(SCHEDULE_PAST_TOLERANCE);
        if (startsAt.isBefore(minStartsAt) || startsAt.isAfter(expiresAt)) {
            throw new IllegalArgumentException(
                    "startsAt must be within 60 seconds before createdAt through expiresAt"
            );
        }
    }

    private static void validateCapacity(Integer maxParticipants) {
        if (maxParticipants == null) {
            return;
        }
        if (maxParticipants < MIN_CAPACITY || maxParticipants > MAX_CAPACITY) {
            throw new IllegalArgumentException(
                    "maxParticipants must be between 2 and 50"
            );
        }
    }

    private static String normalizeRequiredText(
            String raw,
            int maxCodePoints,
            String fieldName
    ) {
        String stripped = stripUnicode(raw);
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        validateCodePointLength(stripped, maxCodePoints, fieldName);
        return stripped;
    }

    private static String normalizeOptionalText(
            String raw,
            int maxCodePoints,
            String fieldName
    ) {
        if (raw == null) {
            return null;
        }
        String stripped = stripUnicode(raw);
        if (stripped.isEmpty()) {
            return null;
        }
        validateCodePointLength(stripped, maxCodePoints, fieldName);
        return stripped;
    }

    private static String stripUnicode(String value) {
        int length = value.length();
        int start = 0;
        while (start < length) {
            int cp = value.codePointAt(start);
            if (!isUnicodeSpace(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }

        int end = length;
        while (end > start) {
            int cp = value.codePointBefore(end);
            if (!isUnicodeSpace(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return value.substring(start, end);
    }

    private static boolean isUnicodeSpace(int codePoint) {
        return Character.isWhitespace(codePoint)
                || Character.isSpaceChar(codePoint);
    }

    private static void validateCodePointLength(
            String value,
            int maxCodePoints,
            String fieldName
    ) {
        if (value.codePointCount(0, value.length()) > maxCodePoints) {
            throw new IllegalArgumentException(
                    fieldName + " must not exceed "
                            + maxCodePoints + " Unicode code points"
            );
        }
    }
}
