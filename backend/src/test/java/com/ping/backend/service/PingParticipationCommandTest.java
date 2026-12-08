package com.ping.backend.service;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingParticipant;
import com.ping.backend.entity.PingParticipantStatus;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.PingHeader;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingRecipientRepository;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.PingAudienceAuthorization;
import com.ping.backend.service.model.ProtectiveParticipationAssessment;
import com.ping.backend.service.model.ProtectiveParticipationStatus;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PingParticipationCommandTest {

    private static final UUID CREATOR = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID PING_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID F1 = UUID.fromString("00000000-0000-0000-0000-000000000201");
    private static final UUID F2 = UUID.fromString("00000000-0000-0000-0000-000000000202");
    private static final UUID PARTICIPANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000301");
    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00.123456Z");

    @Mock
    private PingActorAuthorizationService actorAuthorizationService;
    @Mock
    private PingAccessAuthorizationService accessAuthorizationService;
    @Mock
    private PingParticipantRepository pingParticipantRepository;
    @Mock
    private PingRepository pingRepository;
    @Mock
    private PingRecipientRepository pingRecipientRepository;
    @Mock
    private FriendshipRepository friendshipRepository;
    @Mock
    private UserBlockRepository userBlockRepository;

    private MutableClock clock;
    private PingTransactionService service;

    @BeforeEach
    void setUp() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        clock = new MutableClock(T0.plusSeconds(60), ZoneOffset.UTC);
        service = new PingTransactionService(
                actorAuthorizationService,
                accessAuthorizationService,
                pingParticipantRepository,
                new PingOperationTime(clock),
                pingRepository,
                pingRecipientRepository,
                friendshipRepository,
                userBlockRepository
        );
    }

    @AfterEach
    void clearTransactionContext() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(null);
    }

    private PingHeader header(PingAudienceType audience, PingStatus status) {
        return new PingHeader(PING_ID, CREATOR, audience, status, T0.plus(Duration.ofHours(1)), 3);
    }

    private Ping ping(Integer capacity) {
        return Ping.create(PING_ID, CREATOR, "Hang", PingCategory.OTHER, null, null,
                PingAudienceType.ALL_FRIENDS, null, T0.plus(Duration.ofHours(1)), capacity, T0);
    }

    private void stubJoinPreLock(PingAudienceType audience, PingStatus status) {
        PingHeader header = header(audience, status);
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(header));
        when(accessAuthorizationService.authorizePreLockAudience(header, ACTOR))
                .thenReturn(Optional.of(PingAudienceAuthorization.friend(PING_ID, CREATOR, audience, F1)));
    }

    private void stubJoinLocks(Ping ping, PingAudienceType audience) {
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(ping));
        when(accessAuthorizationService.lockAndAuthorizeJoinRelationship(
                header(audience, PingStatus.ACTIVE), ACTOR, F1)).thenReturn(true);
    }

    private PingParticipant participant(UUID friendshipId, boolean left) {
        PingParticipant p = PingParticipant.join(PARTICIPANT_ID, PING_ID, ACTOR, friendshipId, T0.plusSeconds(5));
        if (left) {
            p.leave(T0.plusSeconds(10));
        }
        return p;
    }

    @Test
    void join_rejectsMissingIneligibleActorMissingPingAndCreatorWithoutLocks() {
        doThrow(new CurrentUserNotFoundException()).when(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        assertThatThrownBy(() -> service.joinPing(ACTOR, PING_ID)).isInstanceOf(CurrentUserNotFoundException.class);

        doThrow(new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE))
                .when(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.ACTOR_NOT_ELIGIBLE);
        verify(pingRepository, never()).findScalarHeaderById(any());

        org.mockito.Mockito.doNothing().when(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.empty());
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        when(pingRepository.findScalarHeaderById(PING_ID))
                .thenReturn(Optional.of(header(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE)));
        assertReason(() -> service.joinPing(CREATOR, PING_ID), PingFailureReason.CREATOR_CANNOT_JOIN);
        verify(pingRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void join_unauthorizedAudienceAndTerminalNeverJoinedRejectedBeforeAggregateLock() {
        PingHeader active = header(PingAudienceType.SELECTED_FRIENDS, PingStatus.ACTIVE);
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(active));
        when(accessAuthorizationService.authorizePreLockAudience(active, ACTOR)).thenReturn(Optional.empty());
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        PingHeader cancelled = header(PingAudienceType.ALL_FRIENDS, PingStatus.CANCELLED);
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(cancelled));
        when(accessAuthorizationService.authorizePreLockAudience(cancelled, ACTOR))
                .thenReturn(Optional.of(PingAudienceAuthorization.friend(PING_ID, CREATOR, PingAudienceType.ALL_FRIENDS, F1)));
        when(accessAuthorizationService.hasValidJoinedParticipation(PING_ID, ACTOR)).thenReturn(false);
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        PingHeader expired = new PingHeader(PING_ID, CREATOR, PingAudienceType.ALL_FRIENDS,
                PingStatus.ACTIVE, T0.plusSeconds(30), 3);
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(expired));
        when(accessAuthorizationService.authorizePreLockAudience(expired, ACTOR))
                .thenReturn(Optional.of(PingAudienceAuthorization.friend(PING_ID, CREATOR, PingAudienceType.ALL_FRIENDS, F1)));
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);
        verify(pingRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void join_lockedRelationshipFailureStopsBeforeClockCapacityAndMutation() {
        stubJoinPreLock(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(ping(3)));
        when(accessAuthorizationService.lockAndAuthorizeJoinRelationship(
                header(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE), ACTOR, F1)).thenReturn(false);

        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        verify(pingParticipantRepository, never()).countAuthoritativeOccupiedFriendSeats(any());
        verify(pingParticipantRepository, never()).persist(any());
    }

    @Test
    void join_firstParticipationCapturesClockAfterLocksAndFreshActorCheck() {
        stubJoinPreLock(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        Ping ping = ping(3);
        when(accessAuthorizationService.lockAndAuthorizeJoinRelationship(
                header(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE), ACTOR, F1)).thenReturn(true);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.empty());
        when(pingParticipantRepository.countAuthoritativeOccupiedFriendSeats(PING_ID)).thenReturn(1L);
        when(pingRepository.findByIdForUpdate(PING_ID)).thenAnswer(inv -> {
            clock.advance(Duration.ofSeconds(30));
            return Optional.of(ping);
        });

        service.joinPing(ACTOR, PING_ID);

        InOrder order = inOrder(actorAuthorizationService, pingRepository, accessAuthorizationService,
                pingParticipantRepository);
        order.verify(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        order.verify(pingRepository).findByIdForUpdate(PING_ID);
        order.verify(accessAuthorizationService).lockAndAuthorizeJoinRelationship(any(), any(), any());
        order.verify(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        order.verify(pingParticipantRepository).findManagedByPingIdAndUserId(PING_ID, ACTOR);
        order.verify(pingParticipantRepository).countAuthoritativeOccupiedFriendSeats(PING_ID);
        order.verify(pingParticipantRepository).persist(any(PingParticipant.class));
        order.verify(pingParticipantRepository).flush();

        ArgumentCaptor<PingParticipant> captor = ArgumentCaptor.forClass(PingParticipant.class);
        verify(pingParticipantRepository).persist(captor.capture());
        assertThat(captor.getValue().getJoinedAt()).isEqualTo(T0.plusSeconds(90));
        assertThat(captor.getValue().getFriendshipId()).isEqualTo(F1);
        assertThat(captor.getValue().getUserId()).isEqualTo(ACTOR);
    }

    @Test
    void join_freshActorEligibilityLossAfterLocksBlocksMutation() {
        stubJoinPreLock(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        stubJoinLocks(ping(3), PingAudienceType.ALL_FRIENDS);
        org.mockito.Mockito.doNothing()
                .doThrow(new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE))
                .when(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);

        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.ACTOR_NOT_ELIGIBLE);
        verify(pingParticipantRepository, never()).persist(any());
    }

    @Test
    void join_validJoinedIsIdempotentEvenWhenFullAndRevokedRowIsNotIdempotent() {
        stubJoinPreLock(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        stubJoinLocks(ping(3), PingAudienceType.ALL_FRIENDS);
        PingParticipant valid = participant(F1, false);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(valid));

        service.joinPing(ACTOR, PING_ID);

        assertThat(valid.getUpdatedAt()).isEqualTo(T0.plusSeconds(5));
        verify(pingParticipantRepository, never()).countAuthoritativeOccupiedFriendSeats(any());
        verify(pingParticipantRepository, never()).flush();

        PingParticipant revoked = participant(F2, false);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(revoked));
        when(pingParticipantRepository.countAuthoritativeOccupiedFriendSeats(PING_ID)).thenReturn(1L);
        service.joinPing(ACTOR, PING_ID);
        assertThat(revoked.getFriendshipId()).isEqualTo(F1);
        assertThat(revoked.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(revoked.getJoinedAt()).isEqualTo(T0.plusSeconds(60));
    }

    @Test
    void join_capacityUsesAuthoritativeSeatsAndUnlimitedPingSkipsCount() {
        stubJoinPreLock(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(ping(3)), Optional.of(ping(null)));
        when(accessAuthorizationService.lockAndAuthorizeJoinRelationship(
                header(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE), ACTOR, F1)).thenReturn(true);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.empty());
        when(pingParticipantRepository.countAuthoritativeOccupiedFriendSeats(PING_ID)).thenReturn(2L);

        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_FULL);
        verify(pingParticipantRepository, never()).persist(any());

        service.joinPing(ACTOR, PING_ID);
        verify(pingParticipantRepository).persist(any(PingParticipant.class));
        verify(pingParticipantRepository).countAuthoritativeOccupiedFriendSeats(PING_ID);
    }

    @Test
    void join_terminalOutcomesDependOnValidJoinedAccessAndBackwardClockFailsClosed() {
        stubJoinPreLock(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        stubJoinLocks(ping(3), PingAudienceType.ALL_FRIENDS);
        clock.setInstant(T0.plus(Duration.ofHours(2)));
        when(accessAuthorizationService.hasValidJoinedParticipation(PING_ID, ACTOR)).thenReturn(true);

        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.empty());
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR))
                .thenReturn(Optional.of(participant(F1, true)));
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR))
                .thenReturn(Optional.of(participant(F2, false)));
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR))
                .thenReturn(Optional.of(participant(F1, false)));
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACTIVE);

        clock.setInstant(T0.minusSeconds(1));
        assertThatThrownBy(() -> service.joinPing(ACTOR, PING_ID)).isInstanceOf(IllegalStateException.class);
        verify(pingParticipantRepository, never()).persist(any());
    }

    @Test
    void join_freshActorPrecedenceOverNormalFalseRelationshipAndNoActorQueryOnContention() {
        stubJoinPreLock(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(ping(3)));
        when(accessAuthorizationService.lockAndAuthorizeJoinRelationship(
                header(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE), ACTOR, F1)).thenReturn(false);

        org.mockito.Mockito.doNothing()
                .doThrow(new CurrentUserNotFoundException())
                .when(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        assertThatThrownBy(() -> service.joinPing(ACTOR, PING_ID)).isInstanceOf(CurrentUserNotFoundException.class);

        org.mockito.Mockito.doNothing()
                .doThrow(new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE))
                .when(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.ACTOR_NOT_ELIGIBLE);

        org.mockito.Mockito.doNothing().when(actorAuthorizationService).requireSociallyEligibleActor(ACTOR);
        when(accessAuthorizationService.lockAndAuthorizeJoinRelationship(
                header(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE), ACTOR, F1))
                .thenThrow(new PingLockContentionException(new SQLException("busy", "55P03")));
        assertThatThrownBy(() -> service.joinPing(ACTOR, PING_ID)).isInstanceOf(PingLockContentionException.class);
        verify(actorAuthorizationService, times(5)).requireSociallyEligibleActor(ACTOR);
    }

    @Test
    void join_leftRejoinSelectedNonRestorationBackwardUpdatedAtAndLockContention() {
        stubJoinPreLock(PingAudienceType.SELECTED_FRIENDS, PingStatus.ACTIVE);
        PingHeader selected = header(PingAudienceType.SELECTED_FRIENDS, PingStatus.ACTIVE);
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(ping(5)));
        when(accessAuthorizationService.lockAndAuthorizeJoinRelationship(selected, ACTOR, F1)).thenReturn(true);
        when(pingParticipantRepository.countAuthoritativeOccupiedFriendSeats(PING_ID)).thenReturn(1L);

        PingParticipant left = participant(F1, true);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(left));
        service.joinPing(ACTOR, PING_ID);
        assertThat(left.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
        assertThat(left.getId()).isEqualTo(PARTICIPANT_ID);
        assertThat(left.getJoinedAt()).isEqualTo(T0.plusSeconds(60));

        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR))
                .thenReturn(Optional.of(participant(F2, false)));
        assertReason(() -> service.joinPing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        PingParticipant future = participant(F1, true);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(future));
        clock.setInstant(T0.plusSeconds(8));
        assertThatThrownBy(() -> service.joinPing(ACTOR, PING_ID)).isInstanceOf(IllegalArgumentException.class);

        when(pingRepository.findByIdForUpdate(PING_ID))
                .thenThrow(new PingLockContentionException(new SQLException("busy", "55P03")));
        assertThatThrownBy(() -> service.joinPing(ACTOR, PING_ID)).isInstanceOf(PingLockContentionException.class);
    }

    @Test
    void leave_preLockRejectsMissingCreatorMissingRevokedAndNeverRequiresSocialEligibility() {
        doThrow(new CurrentUserNotFoundException()).when(actorAuthorizationService).requireExistingActor(ACTOR);
        assertThatThrownBy(() -> service.leavePing(ACTOR, PING_ID)).isInstanceOf(CurrentUserNotFoundException.class);
        org.mockito.Mockito.doNothing().when(actorAuthorizationService).requireExistingActor(ACTOR);

        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.empty());
        assertReason(() -> service.leavePing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        PingHeader header = header(PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE);
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(header));
        assertReason(() -> service.leavePing(CREATOR, PING_ID), PingFailureReason.CREATOR_CANNOT_LEAVE);

        when(accessAuthorizationService.assessProtectiveParticipation(PING_ID, CREATOR, ACTOR)).thenReturn(
                new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.MISSING, null, null),
                new ProtectiveParticipationAssessment(ProtectiveParticipationStatus.REVOKED, PARTICIPANT_ID, F1));
        assertReason(() -> service.leavePing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);
        assertReason(() -> service.leavePing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        verify(pingRepository, never()).findByIdForUpdate(any());
        verify(actorAuthorizationService, never()).requireSociallyEligibleActor(any());
        verify(actorAuthorizationService, never()).isHostSociallyEligible(any());
    }

    private void stubLeave(ProtectiveParticipationStatus pre, ProtectiveParticipationStatus fresh, PingStatus status) {
        PingHeader header = header(PingAudienceType.ALL_FRIENDS, status);
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(header));
        when(accessAuthorizationService.assessProtectiveParticipation(PING_ID, CREATOR, ACTOR))
                .thenReturn(new ProtectiveParticipationAssessment(pre, PARTICIPANT_ID, F1));
        if (status == PingStatus.CANCELLED && pre == ProtectiveParticipationStatus.VALID_LEFT) {
            return;
        }
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(ping(3)));
        when(accessAuthorizationService.lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR, ACTOR, F1))
                .thenReturn(new ProtectiveParticipationAssessment(fresh, PARTICIPANT_ID, F1));
    }

    @Test
    void leave_activeJoinedBecomesLeftAfterLocksFreshExistenceAndClockCapture() {
        stubLeave(ProtectiveParticipationStatus.VALID_JOINED, ProtectiveParticipationStatus.VALID_JOINED, PingStatus.ACTIVE);
        PingParticipant participant = participant(F1, false);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(participant));

        service.leavePing(ACTOR, PING_ID);

        InOrder order = inOrder(actorAuthorizationService, pingRepository, accessAuthorizationService,
                pingParticipantRepository);
        order.verify(actorAuthorizationService).requireExistingActor(ACTOR);
        order.verify(pingRepository).findByIdForUpdate(PING_ID);
        order.verify(accessAuthorizationService)
                .lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR, ACTOR, F1);
        order.verify(actorAuthorizationService).requireExistingActor(ACTOR);
        order.verify(pingParticipantRepository).findManagedByPingIdAndUserId(PING_ID, ACTOR);
        order.verify(pingParticipantRepository).flush();
        assertThat(participant.getStatus()).isEqualTo(PingParticipantStatus.LEFT);
        assertThat(participant.getLeftAt()).isEqualTo(T0.plusSeconds(60));
        assertThat(participant.getFriendshipId()).isEqualTo(F1);
    }

    @Test
    void leave_activeLeftIsNoOpAndTerminalOutcomesPreserveState() {
        stubLeave(ProtectiveParticipationStatus.VALID_LEFT, ProtectiveParticipationStatus.VALID_LEFT, PingStatus.ACTIVE);
        PingParticipant left = participant(F1, true);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(left));
        service.leavePing(ACTOR, PING_ID);
        assertThat(left.getUpdatedAt()).isEqualTo(T0.plusSeconds(10));
        verify(pingParticipantRepository, never()).flush();

        clock.setInstant(T0.plus(Duration.ofHours(2)));
        assertReason(() -> service.leavePing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);
        verify(pingRepository, times(1)).findByIdForUpdate(PING_ID);

        PingParticipant joined = participant(F1, false);
        when(accessAuthorizationService.assessProtectiveParticipation(PING_ID, CREATOR, ACTOR))
                .thenReturn(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.VALID_JOINED, PARTICIPANT_ID, F1));
        when(accessAuthorizationService.lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR, ACTOR, F1))
                .thenReturn(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.VALID_JOINED, PARTICIPANT_ID, F1));
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(joined));
        assertReason(() -> service.leavePing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACTIVE);
        assertThat(joined.getStatus()).isEqualTo(PingParticipantStatus.JOINED);
    }

    @Test
    void leave_freshActorPrecedenceOverRevokedAssessmentAndNoActorQueryOnContention() {
        stubLeave(ProtectiveParticipationStatus.VALID_JOINED, ProtectiveParticipationStatus.REVOKED, PingStatus.ACTIVE);
        org.mockito.Mockito.doNothing()
                .doThrow(new CurrentUserNotFoundException())
                .when(actorAuthorizationService).requireExistingActor(ACTOR);
        assertThatThrownBy(() -> service.leavePing(ACTOR, PING_ID)).isInstanceOf(CurrentUserNotFoundException.class);

        org.mockito.Mockito.doNothing().when(actorAuthorizationService).requireExistingActor(ACTOR);
        when(accessAuthorizationService.lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR, ACTOR, F1))
                .thenThrow(new PingLockContentionException(new SQLException("busy", "55P03")));
        assertThatThrownBy(() -> service.leavePing(ACTOR, PING_ID)).isInstanceOf(PingLockContentionException.class);
        verify(actorAuthorizationService, times(3)).requireExistingActor(ACTOR);
    }

    @Test
    void leave_changedGenerationRevokedFreshStateBackwardClockAndLockContention() {
        stubLeave(ProtectiveParticipationStatus.VALID_JOINED, ProtectiveParticipationStatus.REVOKED, PingStatus.ACTIVE);
        assertReason(() -> service.leavePing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);
        verify(pingParticipantRepository, never()).findManagedByPingIdAndUserId(any(), any());

        when(accessAuthorizationService.lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR, ACTOR, F1))
                .thenReturn(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.VALID_JOINED, PARTICIPANT_ID, F1));
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR))
                .thenReturn(Optional.of(participant(F2, false)));
        assertReason(() -> service.leavePing(ACTOR, PING_ID), PingFailureReason.PING_NOT_ACCESSIBLE);

        PingParticipant late = participant(F1, false);
        when(pingParticipantRepository.findManagedByPingIdAndUserId(PING_ID, ACTOR)).thenReturn(Optional.of(late));
        clock.setInstant(T0.plusSeconds(2));
        assertThatThrownBy(() -> service.leavePing(ACTOR, PING_ID)).isInstanceOf(IllegalArgumentException.class);
        assertThat(late.getStatus()).isEqualTo(PingParticipantStatus.JOINED);

        when(accessAuthorizationService.lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR, ACTOR, F1))
                .thenThrow(new PingLockContentionException(new SQLException("busy", "55P03")));
        assertThatThrownBy(() -> service.leavePing(ACTOR, PING_ID)).isInstanceOf(PingLockContentionException.class);
    }

    private static void assertReason(org.assertj.core.api.ThrowableAssert.ThrowingCallable action,
                                     PingFailureReason expected) {
        assertThatThrownBy(action).isInstanceOfSatisfying(PingException.class,
                ex -> assertThat(ex.getReason()).isEqualTo(expected));
    }
}
