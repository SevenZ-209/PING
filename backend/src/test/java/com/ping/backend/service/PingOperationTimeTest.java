package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.service.model.PingAudienceAuthorization;
import com.ping.backend.service.model.ProtectiveParticipationAssessment;
import com.ping.backend.service.model.ProtectiveParticipationStatus;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class PingOperationTimeTest {

    @Test
    void captureNow_usesInjectedClockAndTruncatesToMicroseconds() {
        Instant initial = Instant.parse("2026-06-01T10:15:30.123456789Z");
        MutableClock clock = new MutableClock(initial, ZoneOffset.UTC);
        PingOperationTime operationTime = new PingOperationTime(clock);

        assertThat(operationTime.captureNow())
                .isEqualTo(Instant.parse("2026-06-01T10:15:30.123456Z"));

        clock.advance(Duration.ofSeconds(45).plusNanos(999));
        assertThat(operationTime.captureNow())
                .isEqualTo(Instant.parse("2026-06-01T10:16:15.123457Z"));
    }

    @Test
    void captureNow_respectsFixedNonSystemClockAndNormalizesTimestamps() {
        Instant deterministicFuture = Instant.parse("2099-01-01T00:00:00.987654321Z");
        Clock fixedClock = Clock.fixed(deterministicFuture, ZoneOffset.UTC);
        PingOperationTime operationTime = new PingOperationTime(fixedClock);

        assertThat(operationTime.captureNow())
                .isEqualTo(Instant.parse("2099-01-01T00:00:00.987654Z"));
        assertThat(operationTime.normalizeTimestamp(
                Instant.parse("2026-06-01T12:00:00.000001999Z")
        )).isEqualTo(Instant.parse("2026-06-01T12:00:00.000001Z"));
        assertThatNullPointerException()
                .isThrownBy(() -> new PingOperationTime(null));
        assertThatNullPointerException()
                .isThrownBy(() -> operationTime.normalizeTimestamp(null));
    }

    @Test
    void exceptionAndAuthorizationModels_enforceInvariantsAndDoNotExposeIds() {
        UUID pingId = UUID.randomUUID();
        UUID creatorId = UUID.randomUUID();
        UUID friendshipId = UUID.randomUUID();

        PingException exception = new PingException(PingFailureReason.PING_NOT_ACCESSIBLE);
        assertThat(exception.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
        assertThat(exception.getMessage())
                .contains("PING_NOT_ACCESSIBLE")
                .doesNotContain(pingId.toString())
                .doesNotContain(creatorId.toString());

        PingAudienceAuthorization creatorAuth = PingAudienceAuthorization.creator(
                pingId,
                creatorId,
                PingAudienceType.ALL_FRIENDS
        );
        assertThat(creatorAuth.creator()).isTrue();
        assertThat(creatorAuth.candidateFriendshipId()).isNull();

        assertThatIllegalArgumentException().isThrownBy(() ->
                new PingAudienceAuthorization(
                        pingId,
                        creatorId,
                        PingAudienceType.ALL_FRIENDS,
                        friendshipId,
                        true
                )
        );
        assertThatIllegalArgumentException().isThrownBy(() ->
                new PingAudienceAuthorization(
                        pingId,
                        creatorId,
                        PingAudienceType.SELECTED_FRIENDS,
                        null,
                        false
                )
        );

        ProtectiveParticipationAssessment missing = new ProtectiveParticipationAssessment(
                ProtectiveParticipationStatus.MISSING,
                null,
                null
        );
        assertThat(missing.isValidForProtectiveLeave()).isFalse();
        assertThatIllegalArgumentException().isThrownBy(() ->
                new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.MISSING,
                        UUID.randomUUID(),
                        null
                )
        );
    }
}
