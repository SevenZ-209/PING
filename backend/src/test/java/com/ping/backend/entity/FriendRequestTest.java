package com.ping.backend.entity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FriendRequestTest {

    private static final UUID REQUEST_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000010");

    private static final UUID REQUESTER_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final UUID RECIPIENT_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    private static final Instant RESOLVED_AT =
            Instant.parse("2026-01-01T00:01:00.123456Z");

    @Test
    void create_validData_createsPendingDirectionalRequest() {
        FriendRequest request = createRequest();

        assertThat(request.getId()).isEqualTo(REQUEST_ID);
        assertThat(request.getRequesterId()).isEqualTo(REQUESTER_ID);
        assertThat(request.getRecipientId()).isEqualTo(RECIPIENT_ID);
        assertThat(request.getStatus())
                .isEqualTo(FriendRequestStatus.PENDING);
        assertThat(request.isPending()).isTrue();
        assertThat(request.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(request.getResolvedAt()).isNull();
    }

    @Test
    void create_reversedParticipants_preservesDirection() {
        FriendRequest request = FriendRequest.create(
                REQUEST_ID,
                RECIPIENT_ID,
                REQUESTER_ID,
                CREATED_AT
        );

        assertThat(request.getRequesterId()).isEqualTo(RECIPIENT_ID);
        assertThat(request.getRecipientId()).isEqualTo(REQUESTER_ID);
    }

    @Test
    void create_nullId_rejects() {
        assertThatThrownBy(() -> FriendRequest.create(
                null,
                REQUESTER_ID,
                RECIPIENT_ID,
                CREATED_AT
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("id is required");
    }

    @Test
    void create_nullRequesterId_rejects() {
        assertThatThrownBy(() -> FriendRequest.create(
                REQUEST_ID,
                null,
                RECIPIENT_ID,
                CREATED_AT
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("requesterId is required");
    }

    @Test
    void create_nullRecipientId_rejects() {
        assertThatThrownBy(() -> FriendRequest.create(
                REQUEST_ID,
                REQUESTER_ID,
                null,
                CREATED_AT
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("recipientId is required");
    }

    @Test
    void create_nullTime_rejects() {
        assertThatThrownBy(() -> FriendRequest.create(
                REQUEST_ID,
                REQUESTER_ID,
                RECIPIENT_ID,
                null
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("now is required");
    }

    @Test
    void create_selfRequest_rejects() {
        assertThatThrownBy(() -> FriendRequest.create(
                REQUEST_ID,
                REQUESTER_ID,
                REQUESTER_ID,
                CREATED_AT
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(
                        "requesterId and recipientId must be different"
                );
    }

    @ParameterizedTest
    @EnumSource(
            value = FriendRequestStatus.class,
            names = {"PENDING"},
            mode = EnumSource.Mode.EXCLUDE
    )
    void pendingRequest_validTerminalTransition_resolvesRequest(
            FriendRequestStatus terminalStatus
    ) {
        FriendRequest request = createRequest();

        transition(request, terminalStatus, RESOLVED_AT);

        assertThat(request.getStatus()).isEqualTo(terminalStatus);
        assertThat(request.isPending()).isFalse();
        assertThat(request.getResolvedAt()).isEqualTo(RESOLVED_AT);
        assertImmutableFields(request);
    }

    static Stream<Arguments> terminalTransitionCombinations() {
        return terminalStatuses().flatMap(originalStatus ->
                terminalStatuses().map(attemptedStatus -> Arguments.of(
                        originalStatus,
                        attemptedStatus
                ))
        );
    }

    @ParameterizedTest(name = "{0} to {1}")
    @MethodSource("terminalTransitionCombinations")
    void terminalRequest_anyFurtherTransition_rejectsAndPreservesState(
            FriendRequestStatus originalStatus,
            FriendRequestStatus attemptedStatus
    ) {
        FriendRequest request = createRequest();
        transition(request, originalStatus, RESOLVED_AT);

        assertThatThrownBy(() -> transition(
                request,
                attemptedStatus,
                RESOLVED_AT.plusSeconds(1)
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Friend request is already resolved");

        assertThat(request.getStatus()).isEqualTo(originalStatus);
        assertThat(request.getResolvedAt()).isEqualTo(RESOLVED_AT);
        assertImmutableFields(request);
    }

    @Test
    void transition_nullTime_rejectsAndPreservesPendingState() {
        FriendRequest request = createRequest();

        assertThatThrownBy(() -> request.accept(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("now is required");

        assertPendingState(request);
    }

    @Test
    void transition_beforeCreation_rejectsAndPreservesPendingState() {
        FriendRequest request = createRequest();

        assertThatThrownBy(() -> request.decline(
                CREATED_AT.minusNanos(1)
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("resolvedAt must not be before createdAt");

        assertPendingState(request);
    }

    @Test
    void transition_atCreation_acceptsEqualTimestamp() {
        FriendRequest request = createRequest();

        request.cancel(CREATED_AT);

        assertThat(request.getStatus())
                .isEqualTo(FriendRequestStatus.CANCELLED);
        assertThat(request.getResolvedAt()).isEqualTo(CREATED_AT);
        assertImmutableFields(request);
    }

    @Test
    void transition_afterCreation_acceptsLaterTimestamp() {
        FriendRequest request = createRequest();

        request.markBlocked(RESOLVED_AT);

        assertThat(request.getStatus())
                .isEqualTo(FriendRequestStatus.BLOCKED);
        assertThat(request.getResolvedAt()).isEqualTo(RESOLVED_AT);
        assertImmutableFields(request);
    }

    private static Stream<FriendRequestStatus> terminalStatuses() {
        return Stream.of(
                FriendRequestStatus.ACCEPTED,
                FriendRequestStatus.DECLINED,
                FriendRequestStatus.CANCELLED,
                FriendRequestStatus.BLOCKED
        );
    }

    private static FriendRequest createRequest() {
        return FriendRequest.create(
                REQUEST_ID,
                REQUESTER_ID,
                RECIPIENT_ID,
                CREATED_AT
        );
    }

    private static void transition(
            FriendRequest request,
            FriendRequestStatus terminalStatus,
            Instant now
    ) {
        switch (terminalStatus) {
            case ACCEPTED -> request.accept(now);
            case DECLINED -> request.decline(now);
            case CANCELLED -> request.cancel(now);
            case BLOCKED -> request.markBlocked(now);
            case PENDING -> throw new IllegalArgumentException(
                    "PENDING is not a terminal status"
            );
        }
    }

    private static void assertPendingState(FriendRequest request) {
        assertThat(request.getStatus())
                .isEqualTo(FriendRequestStatus.PENDING);
        assertThat(request.isPending()).isTrue();
        assertThat(request.getResolvedAt()).isNull();
        assertImmutableFields(request);
    }

    private static void assertImmutableFields(FriendRequest request) {
        assertThat(request.getId()).isEqualTo(REQUEST_ID);
        assertThat(request.getRequesterId()).isEqualTo(REQUESTER_ID);
        assertThat(request.getRecipientId()).isEqualTo(RECIPIENT_ID);
        assertThat(request.getCreatedAt()).isEqualTo(CREATED_AT);
    }
}
