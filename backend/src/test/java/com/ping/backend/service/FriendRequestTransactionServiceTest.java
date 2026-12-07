package com.ping.backend.service;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.FriendRequestParticipants;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FriendRequestTransactionServiceTest {

    private static final UUID ACTOR_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000001"
    );

    private static final UUID RECIPIENT_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000002"
    );

    private static final Instant PRECISE_NOW = Instant.parse(
            "2026-01-02T00:00:00.123456789Z"
    );

    private static final Instant NOW = PRECISE_NOW.truncatedTo(
            ChronoUnit.MICROS
    );

    private static final UserPair PAIR = UserPair.of(
            ACTOR_ID,
            RECIPIENT_ID
    );

    private static final UUID REQUEST_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000010"
    );

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    @Mock
    private UserBlockRepository userBlockRepository;

    @Mock
    private FriendshipRepository friendshipRepository;

    @Mock
    private FriendRequestRepository friendRequestRepository;

    @Mock
    private RelationshipAdvisoryLock advisoryLock;

    @Mock
    private Clock clock;

    private FriendRequestTransactionService service;

    @BeforeEach
    void setUp() {
        service = new FriendRequestTransactionService(
                userRepository,
                userProfileRepository,
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                advisoryLock,
                clock
        );
    }

    @Test
    void send_successUsesApprovedOrderAndPersistsPendingRequest() {
        stubEligibleUsers();
        when(clock.instant()).thenReturn(PRECISE_NOW);
        when(friendRequestRepository.findPendingByPair(PAIR))
                .thenReturn(Optional.empty());
        when(friendRequestRepository.findLatestDeclinedResolvedAt(
                ACTOR_ID,
                RECIPIENT_ID
        )).thenReturn(Optional.empty());

        UUID result = service.send(ACTOR_ID, RECIPIENT_ID);

        ArgumentCaptor<FriendRequest> requestCaptor =
                ArgumentCaptor.forClass(FriendRequest.class);
        InOrder order = inOrder(
                advisoryLock,
                userRepository,
                userProfileRepository,
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                clock
        );

        order.verify(userRepository)
                .existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID);
        order.verify(userProfileRepository).existsById(ACTOR_ID);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(userRepository).findById(ACTOR_ID);
        order.verify(userProfileRepository).existsById(ACTOR_ID);
        order.verify(userRepository).findById(RECIPIENT_ID);
        order.verify(userProfileRepository).existsById(RECIPIENT_ID);
        order.verify(userBlockRepository).existsEitherDirection(
                ACTOR_ID,
                RECIPIENT_ID
        );
        order.verify(friendshipRepository).existsActiveByPair(PAIR);
        order.verify(friendRequestRepository).findPendingByPair(PAIR);
        order.verify(clock).instant();
        order.verify(friendRequestRepository)
                .findLatestDeclinedResolvedAt(ACTOR_ID, RECIPIENT_ID);
        order.verify(friendRequestRepository).persist(requestCaptor.capture());
        order.verify(friendRequestRepository).flush();

        FriendRequest request = requestCaptor.getValue();
        assertThat(result).isEqualTo(request.getId());
        assertThat(request.getRequesterId()).isEqualTo(ACTOR_ID);
        assertThat(request.getRecipientId()).isEqualTo(RECIPIENT_ID);
        assertThat(request.isPending()).isTrue();
        assertThat(request.getCreatedAt()).isEqualTo(NOW);
        assertThat(request.getResolvedAt()).isNull();
    }

    @Test
    void send_nullInputsAreRejectedBeforeLocking() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.send(null, RECIPIENT_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.send(ACTOR_ID, null))
                .withMessage("recipientId is required");

        verifyNoInteractions(advisoryLock);
    }

    @Test
    void send_selfRequestIsRejectedBeforeLocking() {
        assertReason(
                () -> service.send(ACTOR_ID, ACTOR_ID),
                FriendRequestFailureReason.SELF_REQUEST
        );

        verifyNoInteractions(advisoryLock);
    }

    @Test
    void send_missingActorFailsBeforeLock() {
        when(userRepository.existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID))
                .thenReturn(false);

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verify(userRepository)
                .existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID);
        verify(userRepository, never()).findById(any());
        verifyNoInteractions(
                advisoryLock,
                userProfileRepository,
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                clock
        );
    }

    @Test
    void send_actorWithoutProfileFailsBeforeLock() {
        when(userRepository.existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID))
                .thenReturn(true);
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(false);

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verifyNoInteractions(
                advisoryLock,
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                clock
        );
    }

    @Test
    void send_actorBecomingIneligibleAfterLockFailsOnPostLockRevalidation() {
        when(userRepository.existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID))
                .thenReturn(true);
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(true);
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, false)));

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        InOrder order = inOrder(userRepository, userProfileRepository, advisoryLock);
        order.verify(userRepository)
                .existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID);
        order.verify(userProfileRepository).existsById(ACTOR_ID);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(userRepository).findById(ACTOR_ID);
        verify(userRepository, never()).findById(RECIPIENT_ID);
        verifyNoInteractions(
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                clock
        );
    }

    @Test
    void send_actorProfileRemovedAfterLockFailsOnPostLockRevalidation() {
        when(userRepository.existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID))
                .thenReturn(true);
        when(userProfileRepository.existsById(ACTOR_ID))
                .thenReturn(true, false);
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, true)));

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verify(advisoryLock).acquire(PAIR);
        verify(userRepository, never()).findById(RECIPIENT_ID);
        verifyNoInteractions(
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                clock
        );
    }

    @Test
    void send_ineligibleRecipientUsesNonLeakingFailure() {
        stubEligibleActor();
        when(userRepository.findById(RECIPIENT_ID))
                .thenReturn(Optional.of(user(RECIPIENT_ID, false)));

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        verifyNoInteractions(userBlockRepository, friendRequestRepository);
    }

    @Test
    void send_bilateralBlockUsesNonLeakingFailure() {
        stubEligibleUsers();
        when(userBlockRepository.existsEitherDirection(
                ACTOR_ID,
                RECIPIENT_ID
        )).thenReturn(true);

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        verifyNoInteractions(friendRequestRepository);
    }

    @Test
    void send_activeFriendshipFailsBeforePendingLookup() {
        stubEligibleUsers();
        when(friendshipRepository.existsActiveByPair(PAIR)).thenReturn(true);

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.ALREADY_FRIENDS
        );

        verifyNoInteractions(friendRequestRepository);
    }

    @Test
    void send_sameDirectionPendingRequestFails() {
        assertPendingRequestFails(FriendRequest.create(
                UUID.randomUUID(),
                ACTOR_ID,
                RECIPIENT_ID,
                NOW.minusSeconds(10)
        ));
    }

    @Test
    void send_crossedPendingRequestFailsWithoutAutoAccept() {
        assertPendingRequestFails(FriendRequest.create(
                UUID.randomUUID(),
                RECIPIENT_ID,
                ACTOR_ID,
                NOW.minusSeconds(10)
        ));
    }

    @Test
    void send_activeDirectionalCooldownFails() {
        Instant declinedAt = NOW.minus(Duration.ofHours(23));
        stubReadyForCooldown(Optional.of(declinedAt));
        when(friendshipRepository.existsCreatedAtOrAfter(
                PAIR,
                declinedAt
        )).thenReturn(false);

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE
        );

        verify(friendRequestRepository, never()).persist(any());
    }

    @Test
    void send_exactlyAtCooldownBoundaryAllowsWithoutHistoryQuery() {
        Instant declinedAt = NOW.minus(Duration.ofHours(24));
        stubReadyForCooldown(Optional.of(declinedAt));

        service.send(ACTOR_ID, RECIPIENT_ID);

        verify(friendshipRepository, never())
                .existsCreatedAtOrAfter(any(), any());
        verify(friendRequestRepository).flush();
    }

    @Test
    void send_afterCooldownAllowsWithoutHistoryQuery() {
        Instant declinedAt = NOW.minus(Duration.ofHours(25));
        stubReadyForCooldown(Optional.of(declinedAt));

        service.send(ACTOR_ID, RECIPIENT_ID);

        verify(friendshipRepository, never())
                .existsCreatedAtOrAfter(any(), any());
    }

    @Test
    void send_noDeclineAllowsWithoutHistoryQuery() {
        stubReadyForCooldown(Optional.empty());

        service.send(ACTOR_ID, RECIPIENT_ID);

        verify(friendshipRepository, never())
                .existsCreatedAtOrAfter(any(), any());
    }

    @Test
    void send_friendshipCreatedAtDeclineTimeSupersedesCooldown() {
        Instant declinedAt = NOW.minus(Duration.ofHours(1));
        stubReadyForCooldown(Optional.of(declinedAt));
        when(friendshipRepository.existsCreatedAtOrAfter(
                PAIR,
                declinedAt
        )).thenReturn(true);

        service.send(ACTOR_ID, RECIPIENT_ID);

        verify(friendRequestRepository).flush();
    }

    @Test
    void send_lockContentionPropagatesWithoutPostLockStateReads() {
        stubPreLockEligibleActor();
        RelationshipLockContentionException failure =
                new RelationshipLockContentionException(
                        new SQLException("timeout", "55P03")
                );
        org.mockito.Mockito.doThrow(failure)
                .when(advisoryLock).acquire(PAIR);

        assertThatThrownBy(() -> service.send(ACTOR_ID, RECIPIENT_ID))
                .isSameAs(failure);

        verify(userRepository, never()).findById(any());
        verifyNoInteractions(
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                clock
        );
    }

    @Test
    void send_persistenceFailurePropagatesAndDoesNotFlush() {
        stubReadyForCooldown(Optional.empty());
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("failure");
        org.mockito.Mockito.doThrow(failure)
                .when(friendRequestRepository).persist(any());

        assertThatThrownBy(() -> service.send(ACTOR_ID, RECIPIENT_ID))
                .isSameAs(failure);

        verify(friendRequestRepository, never()).flush();
    }

    @Test
    void send_flushFailurePropagatesAfterPersist() {
        stubReadyForCooldown(Optional.empty());
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("failure");
        org.mockito.Mockito.doThrow(failure)
                .when(friendRequestRepository).flush();

        assertThatThrownBy(() -> service.send(ACTOR_ID, RECIPIENT_ID))
                .isSameAs(failure);

        verify(friendRequestRepository).persist(any(FriendRequest.class));
    }

    @Test
    void accept_successUsesApprovedOrderAndCreatesCanonicalFriendship() {
        FriendRequest request = pendingRequest();
        stubAcceptReady(request);

        UUID result = service.accept(RECIPIENT_ID, REQUEST_ID);

        ArgumentCaptor<Friendship> friendshipCaptor =
                ArgumentCaptor.forClass(Friendship.class);
        InOrder order = inOrder(
                friendRequestRepository,
                advisoryLock,
                userRepository,
                userProfileRepository,
                userBlockRepository,
                friendshipRepository,
                clock
        );
        order.verify(friendRequestRepository)
                .findParticipantsById(REQUEST_ID);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(friendRequestRepository).findById(REQUEST_ID);
        order.verify(userRepository).findById(RECIPIENT_ID);
        order.verify(userProfileRepository).existsById(RECIPIENT_ID);
        order.verify(userRepository).findById(ACTOR_ID);
        order.verify(userProfileRepository).existsById(ACTOR_ID);
        order.verify(userBlockRepository).existsEitherDirection(
                ACTOR_ID,
                RECIPIENT_ID
        );
        order.verify(friendshipRepository).existsActiveByPair(PAIR);
        order.verify(clock).instant();
        order.verify(friendshipRepository)
                .persist(friendshipCaptor.capture());
        order.verify(friendshipRepository).flush();

        Friendship friendship = friendshipCaptor.getValue();
        assertThat(result).isEqualTo(friendship.getId());
        assertThat(friendship.getUserLowId()).isEqualTo(PAIR.lowId());
        assertThat(friendship.getUserHighId()).isEqualTo(PAIR.highId());
        assertThat(friendship.getCreatedAt()).isEqualTo(NOW);
        assertThat(request.getStatus().name()).isEqualTo("ACCEPTED");
        assertThat(request.getResolvedAt()).isEqualTo(NOW);
        assertThat(request.getResolvedAt()).isEqualTo(
                friendship.getCreatedAt()
        );
        verify(friendRequestRepository, never())
                .findLatestDeclinedResolvedAt(any(), any());
        verify(friendshipRepository, never())
                .existsCreatedAtOrAfter(any(), any());
    }

    @Test
    void accept_nullInputsAreRejectedBeforeParticipantLookup() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.accept(null, REQUEST_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.accept(RECIPIENT_ID, null))
                .withMessage("requestId is required");

        verifyNoInteractions(friendRequestRepository, advisoryLock);
    }

    @Test
    void accept_missingParticipantProjectionIsNotAccessible() {
        when(friendRequestRepository.findParticipantsById(REQUEST_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verifyNoInteractions(advisoryLock, friendshipRepository);
    }

    @Test
    void accept_lockFailurePreventsFreshLookupAndMutation() {
        stubParticipants();
        RelationshipLockContentionException failure =
                new RelationshipLockContentionException(
                        new SQLException("timeout", "55P03")
                );
        org.mockito.Mockito.doThrow(failure)
                .when(advisoryLock).acquire(PAIR);

        assertThatThrownBy(() -> service.accept(RECIPIENT_ID, REQUEST_ID))
                .isSameAs(failure);

        verify(friendRequestRepository, never()).findById(REQUEST_ID);
        verifyNoInteractions(friendshipRepository, clock);
    }

    @Test
    void accept_requestMissingAfterLockIsNotAccessible() {
        stubParticipants();
        when(friendRequestRepository.findById(REQUEST_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        InOrder order = inOrder(
                friendRequestRepository,
                advisoryLock
        );
        order.verify(friendRequestRepository)
                .findParticipantsById(REQUEST_ID);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(friendRequestRepository).findById(REQUEST_ID);
        verifyNoInteractions(friendshipRepository, clock);
    }

    @Test
    void accept_participantMismatchFailsSafelyWithoutMutation() {
        stubParticipants();
        FriendRequest mismatched = FriendRequest.create(
                REQUEST_ID,
                ACTOR_ID,
                UUID.randomUUID(),
                NOW.minusSeconds(10)
        );
        when(friendRequestRepository.findById(REQUEST_ID))
                .thenReturn(Optional.of(mismatched));

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verifyNoInteractions(userRepository, friendshipRepository, clock);
    }

    @Test
    void accept_requesterAndUnrelatedActorCannotAcquireLock() {
        stubParticipants();

        assertReason(
                () -> service.accept(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        UUID unrelatedId = UUID.randomUUID();
        assertReason(
                () -> service.accept(unrelatedId, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verify(friendRequestRepository, never()).findById(any());
        verifyNoInteractions(
                advisoryLock,
                userRepository,
                userProfileRepository,
                userBlockRepository,
                friendshipRepository,
                clock
        );
    }

    @Test
    void accept_authorizationPrecedesTerminalStateDisclosureWithoutLock() {
        stubParticipants();

        assertReason(
                () -> service.accept(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verify(friendRequestRepository, never()).findById(any());
        verifyNoInteractions(advisoryLock, userRepository, friendshipRepository, clock);
    }

    @Test
    void accept_authorizedRecipientCannotRepeatTerminalRequest() {
        FriendRequest terminal = pendingRequest();
        terminal.accept(NOW.minusSeconds(1));
        stubResolutionThroughFreshLookup(terminal);

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );

        verifyNoInteractions(userRepository, friendshipRepository, clock);
    }

    @Test
    void accept_ineligibleActorFailsBeforeRequesterLookup() {
        FriendRequest request = pendingRequest();
        stubResolutionThroughFreshLookup(request);
        when(userRepository.findById(RECIPIENT_ID))
                .thenReturn(Optional.of(user(RECIPIENT_ID, false)));

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verify(userRepository, never()).findById(ACTOR_ID);
        verifyNoInteractions(friendshipRepository, clock);
    }

    @Test
    void accept_ineligibleRequesterUsesNonLeakingFailure() {
        FriendRequest request = pendingRequest();
        stubResolutionThroughFreshLookup(request);
        when(userRepository.findById(RECIPIENT_ID))
                .thenReturn(Optional.of(user(RECIPIENT_ID, true)));
        when(userProfileRepository.existsById(RECIPIENT_ID))
                .thenReturn(true);
        when(userRepository.findById(ACTOR_ID)).thenReturn(Optional.empty());

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        verifyNoInteractions(friendshipRepository, clock);
    }

    @Test
    void accept_bilateralBlockUsesNonLeakingFailure() {
        FriendRequest request = pendingRequest();
        stubAcceptEligible(request);
        when(userBlockRepository.existsEitherDirection(
                ACTOR_ID,
                RECIPIENT_ID
        )).thenReturn(true);

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.TARGET_UNAVAILABLE
        );

        verify(friendshipRepository, never()).existsActiveByPair(PAIR);
        verifyNoInteractions(clock);
    }

    @Test
    void accept_activeFriendshipFailsBeforeClockAndMutation() {
        FriendRequest request = pendingRequest();
        stubAcceptEligible(request);
        when(friendshipRepository.existsActiveByPair(PAIR)).thenReturn(true);

        assertReason(
                () -> service.accept(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.ALREADY_FRIENDS
        );

        verifyNoInteractions(clock);
        verify(friendshipRepository, never()).persist(any());
    }

    @Test
    void accept_persistenceFailurePropagatesWithoutFlush() {
        FriendRequest request = pendingRequest();
        stubAcceptReady(request);
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("failure");
        org.mockito.Mockito.doThrow(failure)
                .when(friendshipRepository).persist(any());

        assertThatThrownBy(() -> service.accept(RECIPIENT_ID, REQUEST_ID))
                .isSameAs(failure);

        verify(friendshipRepository, never()).flush();
    }

    @Test
    void decline_successUsesRecipientRoleAndManagedDirtyChecking() {
        FriendRequest request = pendingRequest();
        stubResolutionThroughFreshLookup(request);
        when(userRepository.existsById(RECIPIENT_ID)).thenReturn(true);
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.decline(RECIPIENT_ID, REQUEST_ID);

        InOrder order = inOrder(
                friendRequestRepository,
                advisoryLock,
                userRepository,
                clock
        );
        order.verify(friendRequestRepository)
                .findParticipantsById(REQUEST_ID);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(friendRequestRepository).findById(REQUEST_ID);
        order.verify(userRepository).existsById(RECIPIENT_ID);
        order.verify(clock).instant();
        order.verify(friendRequestRepository).flush();

        assertThat(request.getStatus().name()).isEqualTo("DECLINED");
        assertThat(request.getResolvedAt()).isEqualTo(NOW);
        assertThat(request.getId()).isEqualTo(REQUEST_ID);
        assertThat(request.getRequesterId()).isEqualTo(ACTOR_ID);
        assertThat(request.getRecipientId()).isEqualTo(RECIPIENT_ID);
        assertThat(request.getCreatedAt()).isEqualTo(NOW.minusSeconds(10));
        verifyNoInteractions(
                userProfileRepository,
                userBlockRepository,
                friendshipRepository
        );
        verify(friendRequestRepository, never())
                .findLatestDeclinedResolvedAt(any(), any());
    }

    @Test
    void cancel_successUsesRequesterRoleAndManagedDirtyChecking() {
        FriendRequest request = pendingRequest();
        stubResolutionThroughFreshLookup(request);
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.cancel(ACTOR_ID, REQUEST_ID);

        InOrder order = inOrder(
                friendRequestRepository,
                advisoryLock,
                userRepository,
                clock
        );
        order.verify(friendRequestRepository)
                .findParticipantsById(REQUEST_ID);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(friendRequestRepository).findById(REQUEST_ID);
        order.verify(userRepository).existsById(ACTOR_ID);
        order.verify(clock).instant();
        order.verify(friendRequestRepository).flush();

        assertThat(request.getStatus().name()).isEqualTo("CANCELLED");
        assertThat(request.getResolvedAt()).isEqualTo(NOW);
        assertThat(request.getId()).isEqualTo(REQUEST_ID);
        assertThat(request.getRequesterId()).isEqualTo(ACTOR_ID);
        assertThat(request.getRecipientId()).isEqualTo(RECIPIENT_ID);
        assertThat(request.getCreatedAt()).isEqualTo(NOW.minusSeconds(10));
        verifyNoInteractions(
                userProfileRepository,
                userBlockRepository,
                friendshipRepository
        );
        verify(friendRequestRepository, never())
                .findLatestDeclinedResolvedAt(any(), any());
    }

    @Test
    void resolution_nullInputsAreRejectedBeforeLookup() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.decline(null, REQUEST_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.decline(RECIPIENT_ID, null))
                .withMessage("requestId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.cancel(null, REQUEST_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.cancel(ACTOR_ID, null))
                .withMessage("requestId is required");

        verifyNoInteractions(friendRequestRepository, advisoryLock);
    }

    @Test
    void decline_missingParticipantProjectionIsNotAccessible() {
        when(friendRequestRepository.findParticipantsById(REQUEST_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.decline(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verifyNoInteractions(advisoryLock, userRepository, clock);
    }

    @Test
    void cancel_requestMissingAfterLockIsNotAccessible() {
        stubParticipants();
        when(friendRequestRepository.findById(REQUEST_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.cancel(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        InOrder order = inOrder(friendRequestRepository, advisoryLock);
        order.verify(friendRequestRepository)
                .findParticipantsById(REQUEST_ID);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(friendRequestRepository).findById(REQUEST_ID);
        verifyNoInteractions(userRepository, clock);
    }

    @Test
    void resolution_participantMismatchFailsWithoutMutation() {
        stubParticipants();
        FriendRequest mismatched = FriendRequest.create(
                REQUEST_ID,
                ACTOR_ID,
                UUID.randomUUID(),
                NOW.minusSeconds(10)
        );
        when(friendRequestRepository.findById(REQUEST_ID))
                .thenReturn(Optional.of(mismatched));

        assertReason(
                () -> service.decline(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        assertThat(mismatched.isPending()).isTrue();
        verifyNoInteractions(userRepository, clock);
        verify(friendRequestRepository, never()).flush();
    }

    @Test
    void cancel_missingParticipantProjectionIsNotAccessibleWithoutLock() {
        when(friendRequestRepository.findParticipantsById(REQUEST_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.cancel(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verify(friendRequestRepository, never()).findById(any());
        verifyNoInteractions(advisoryLock, userRepository, clock);
    }

    @Test
    void resolution_wrongActorDirectionDoesNotAcquireLockOrMutate() {
        stubParticipants();

        assertReason(
                () -> service.decline(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> service.cancel(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> service.decline(UUID.randomUUID(), REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> service.cancel(UUID.randomUUID(), REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verify(friendRequestRepository, never()).findById(any());
        verify(friendRequestRepository, never()).flush();
        verifyNoInteractions(
                advisoryLock,
                userRepository,
                userProfileRepository,
                userBlockRepository,
                friendshipRepository,
                clock
        );
    }

    @Test
    void resolution_authorizationPrecedesTerminalStateDisclosure() {
        stubParticipants();

        assertReason(
                () -> service.decline(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> service.cancel(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        verify(friendRequestRepository, never()).findById(any());
        verifyNoInteractions(advisoryLock, userRepository, clock);
    }

    @Test
    void resolution_authorizedActorCannotRepeatTerminalOperation() {
        FriendRequest terminal = pendingRequest();
        terminal.decline(NOW.minusSeconds(1));
        stubResolutionThroughFreshLookup(terminal);

        assertReason(
                () -> service.decline(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );
        assertReason(
                () -> service.cancel(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );

        assertThat(terminal.getResolvedAt()).isEqualTo(NOW.minusSeconds(1));
        verifyNoInteractions(userRepository, clock);
    }

    @Test
    void resolution_missingAuthorizedActorFailsAfterPendingValidation() {
        FriendRequest declineRequest = pendingRequest();
        stubResolutionThroughFreshLookup(declineRequest);
        when(userRepository.existsById(RECIPIENT_ID)).thenReturn(false);

        assertReason(
                () -> service.decline(RECIPIENT_ID, REQUEST_ID),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        FriendRequest cancelRequest = pendingRequest();
        when(friendRequestRepository.findById(REQUEST_ID))
                .thenReturn(Optional.of(cancelRequest));
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        assertReason(
                () -> service.cancel(ACTOR_ID, REQUEST_ID),
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE
        );

        assertThat(declineRequest.isPending()).isTrue();
        assertThat(cancelRequest.isPending()).isTrue();
        verifyNoInteractions(userProfileRepository, clock);
    }

    @Test
    void resolution_lockFailurePreventsFreshLookupAndMutation() {
        stubParticipants();
        RelationshipLockContentionException failure =
                new RelationshipLockContentionException(
                        new SQLException("timeout", "55P03")
                );
        org.mockito.Mockito.doThrow(failure)
                .when(advisoryLock).acquire(PAIR);

        assertThatThrownBy(() -> service.cancel(ACTOR_ID, REQUEST_ID))
                .isSameAs(failure);

        verify(friendRequestRepository, never()).findById(REQUEST_ID);
        verify(friendRequestRepository, never()).flush();
        verifyNoInteractions(userRepository, clock);
    }

    @Test
    void resolution_flushFailurePropagates() {
        FriendRequest request = pendingRequest();
        stubResolutionThroughFreshLookup(request);
        when(userRepository.existsById(RECIPIENT_ID)).thenReturn(true);
        when(clock.instant()).thenReturn(PRECISE_NOW);
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("failure");
        org.mockito.Mockito.doThrow(failure)
                .when(friendRequestRepository).flush();

        assertThatThrownBy(() ->
                service.decline(RECIPIENT_ID, REQUEST_ID)
        ).isSameAs(failure);
    }

    private void assertPendingRequestFails(FriendRequest pending) {
        stubEligibleUsers();
        when(friendRequestRepository.findPendingByPair(PAIR))
                .thenReturn(Optional.of(pending));

        assertReason(
                () -> service.send(ACTOR_ID, RECIPIENT_ID),
                FriendRequestFailureReason.PENDING_REQUEST_EXISTS
        );

        verify(friendRequestRepository, never()).persist(any());
    }

    private FriendRequest pendingRequest() {
        return FriendRequest.create(
                REQUEST_ID,
                ACTOR_ID,
                RECIPIENT_ID,
                NOW.minusSeconds(10)
        );
    }

    private void stubParticipants() {
        when(friendRequestRepository.findParticipantsById(REQUEST_ID))
                .thenReturn(Optional.of(new FriendRequestParticipants(
                        ACTOR_ID,
                        RECIPIENT_ID
                )));
    }

    private void stubResolutionThroughFreshLookup(FriendRequest request) {
        stubParticipants();
        when(friendRequestRepository.findById(REQUEST_ID))
                .thenReturn(Optional.of(request));
    }

    private void stubAcceptEligible(FriendRequest request) {
        stubResolutionThroughFreshLookup(request);
        stubPostLockEligibleUsers();
    }

    private void stubAcceptReady(FriendRequest request) {
        stubAcceptEligible(request);
        when(clock.instant()).thenReturn(PRECISE_NOW);
    }

    private void stubReadyForCooldown(Optional<Instant> declinedAt) {
        stubEligibleUsers();
        when(clock.instant()).thenReturn(PRECISE_NOW);
        when(friendRequestRepository.findPendingByPair(PAIR))
                .thenReturn(Optional.empty());
        when(friendRequestRepository.findLatestDeclinedResolvedAt(
                ACTOR_ID,
                RECIPIENT_ID
        )).thenReturn(declinedAt);
    }

    private void stubEligibleUsers() {
        stubPreLockEligibleActor();
        stubPostLockEligibleUsers();
    }

    private void stubPostLockEligibleUsers() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, true)));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(true);
        when(userRepository.findById(RECIPIENT_ID))
                .thenReturn(Optional.of(user(RECIPIENT_ID, true)));
        when(userProfileRepository.existsById(RECIPIENT_ID))
                .thenReturn(true);
    }

    private void stubPreLockEligibleActor() {
        when(userRepository.existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID))
                .thenReturn(true);
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    private void stubEligibleActor() {
        stubPreLockEligibleActor();
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, true)));
    }

    private User user(UUID id, boolean verified) {
        Instant createdAt = NOW.minus(Duration.ofDays(1));

        return new User(
                id,
                id + "@example.com",
                "password-hash",
                "Test User",
                createdAt,
                createdAt,
                verified ? createdAt : null
        );
    }

    private void assertReason(
            Runnable operation,
            FriendRequestFailureReason reason
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(reason)
                );
    }
}
