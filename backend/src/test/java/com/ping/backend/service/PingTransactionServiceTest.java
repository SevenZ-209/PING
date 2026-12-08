package com.ping.backend.service;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.LockedRecipientFriendship;
import com.ping.backend.repository.PingHeader;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.repository.PingRecipientRepository;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.UpdatePingCommand;
import com.ping.backend.support.MutableClock;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PingTransactionServiceTest {

    private static final UUID CREATOR_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID OTHER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000099");
    private static final UUID FRIEND_B = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID FRIEND_C = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID F_AB = UUID.fromString("00000000-0000-0000-0000-000000000202");
    private static final UUID F_AB_NEW = UUID.fromString("00000000-0000-0000-0000-000000000999");
    private static final UUID F_AC = UUID.fromString("00000000-0000-0000-0000-000000000203");
    private static final UUID PING_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00.123456Z");

    @Mock
    private PingActorAuthorizationService actorAuthorizationService;

    @Mock
    private PingRepository pingRepository;

    @Mock
    private PingRecipientRepository pingRecipientRepository;

    @Mock
    private FriendshipRepository friendshipRepository;

    @Mock
    private UserBlockRepository userBlockRepository;

    @Mock
    private PingAccessAuthorizationService accessAuthorizationService;

    @Mock
    private com.ping.backend.repository.PingParticipantRepository pingParticipantRepository;

    private MutableClock clock;
    private PingTransactionService service;

    @BeforeEach
    void setUp() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        clock = new MutableClock(T0, ZoneOffset.UTC);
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

    @org.junit.jupiter.api.AfterEach
    void clearTransactionContext() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(null);
    }

    @Test
    void strictTransactionGuard_failsClosedWithoutActiveTransactionReadOnlyOrExplicitReadCommitted() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        assertThatThrownBy(() -> service.cancelPing(CREATOR_ID, PING_ID))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        assertThatThrownBy(() -> service.joinPing(CREATOR_ID, PING_ID))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);

        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(null);
        assertThatThrownBy(() -> service.leavePing(CREATOR_ID, PING_ID))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);

        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        assertThatThrownBy(() -> service.editPing(CREATOR_ID, PING_ID, UpdatePingCommand.noteOnly("x")))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
        assertThatThrownBy(() -> service.createPing(CREATOR_ID, new CreatePingCommand(
                "t", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, null
        ))).isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);

        verifyNoInteractions(pingRepository, actorAuthorizationService);
    }

    @Test
    void createPing_allFriendsDerivesLifetimeWithoutRecipientsOrFriendLocks() {
        CreatePingCommand command = new CreatePingCommand(
                "Coffee", PingCategory.COFFEE, "Cafe", null,
                PingAudienceType.ALL_FRIENDS, null, T0.plusSeconds(120), 60, 5
        );

        UUID pingId = service.createPing(CREATOR_ID, command);

        InOrder order = inOrder(actorAuthorizationService, pingRepository);
        order.verify(actorAuthorizationService).requireSociallyEligibleActor(CREATOR_ID);
        order.verify(pingRepository).persist(any(Ping.class));
        order.verify(pingRepository).flush();
        verifyNoInteractions(friendshipRepository, userBlockRepository, pingRecipientRepository);

        ArgumentCaptor<Ping> pingCaptor = ArgumentCaptor.forClass(Ping.class);
        verify(pingRepository).persist(pingCaptor.capture());
        Ping saved = pingCaptor.getValue();
        assertThat(saved.getId()).isEqualTo(pingId);
        assertThat(saved.getCreatedAt()).isEqualTo(T0);
        assertThat(saved.getUpdatedAt()).isEqualTo(T0);
        assertThat(saved.getExpiresAt()).isEqualTo(T0.plus(Duration.ofMinutes(60)));
        assertThat(saved.getStartsAt()).isEqualTo(T0.plusSeconds(120));
    }

    @Test
    @SuppressWarnings("unchecked")
    void createPing_selectedFriendsCapturesClockAfterLocksAndBindsExactGenerations() {
        when(actorAuthorizationService.isSociallyEligible(FRIEND_B)).thenReturn(true);
        when(actorAuthorizationService.isSociallyEligible(FRIEND_C)).thenReturn(true);
        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_B)).thenReturn(false);
        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_C)).thenReturn(false);
        when(friendshipRepository.findActiveFriendshipIdByPair(UserPair.of(CREATOR_ID, FRIEND_B)))
                .thenReturn(Optional.of(F_AB));
        when(friendshipRepository.findActiveFriendshipIdByPair(UserPair.of(CREATOR_ID, FRIEND_C)))
                .thenReturn(Optional.of(F_AC));

        when(friendshipRepository.lockActiveFriendshipsForShareOrdered(eq(CREATOR_ID), any()))
                .thenAnswer(inv -> {
                    clock.advance(Duration.ofSeconds(30));
                    return List.of(
                            new LockedRecipientFriendship(FRIEND_B, F_AB),
                            new LockedRecipientFriendship(FRIEND_C, F_AC)
                    );
                });

        CreatePingCommand command = new CreatePingCommand(
                "Lunch", PingCategory.FOOD, null, "Top",
                PingAudienceType.SELECTED_FRIENDS, List.of(FRIEND_B, FRIEND_C),
                T0.minusSeconds(20), 15, null
        );

        UUID pingId = service.createPing(CREATOR_ID, command);
        Instant postWaitNow = T0.plusSeconds(30);

        InOrder order = inOrder(
                actorAuthorizationService,
                friendshipRepository,
                pingRepository,
                pingRecipientRepository
        );
        order.verify(actorAuthorizationService).requireSociallyEligibleActor(CREATOR_ID);
        order.verify(friendshipRepository).lockActiveFriendshipsForShareOrdered(eq(CREATOR_ID), any());
        order.verify(actorAuthorizationService).requireSociallyEligibleActor(CREATOR_ID);
        order.verify(pingRepository).persist(any(Ping.class));
        order.verify(pingRecipientRepository).persistAll(any());
        order.verify(pingRepository).flush();
        order.verify(pingRecipientRepository).flush();

        ArgumentCaptor<Ping> pingCaptor = ArgumentCaptor.forClass(Ping.class);
        verify(pingRepository).persist(pingCaptor.capture());
        assertThat(pingCaptor.getValue().getCreatedAt()).isEqualTo(postWaitNow);
        assertThat(pingCaptor.getValue().getExpiresAt()).isEqualTo(postWaitNow.plus(Duration.ofMinutes(15)));

        ArgumentCaptor<List<PingRecipient>> recCaptor = ArgumentCaptor.forClass(List.class);
        verify(pingRecipientRepository).persistAll(recCaptor.capture());
        assertThat(recCaptor.getValue()).hasSize(2);
        assertThat(recCaptor.getValue())
                .allSatisfy(rec -> {
                    assertThat(rec.getId().getPingId()).isEqualTo(pingId);
                    assertThat(rec.getCreatedAt()).isEqualTo(postWaitNow);
                });
        assertThat(recCaptor.getValue())
                .extracting(r -> r.getId().getRecipientId(), PingRecipient::getFriendshipId)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(FRIEND_B, F_AB),
                        org.assertj.core.groups.Tuple.tuple(FRIEND_C, F_AC)
                );
    }

    @Test
    void createPing_selectedFriendsRejectsF1ReplacementPostLockIneligibilityAndScheduleRegression() {
        when(actorAuthorizationService.isSociallyEligible(FRIEND_B)).thenReturn(true);
        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_B)).thenReturn(false);
        when(friendshipRepository.findActiveFriendshipIdByPair(UserPair.of(CREATOR_ID, FRIEND_B)))
                .thenReturn(Optional.of(F_AB));

        when(friendshipRepository.lockActiveFriendshipsForShareOrdered(eq(CREATOR_ID), any()))
                .thenReturn(List.of(new LockedRecipientFriendship(FRIEND_B, F_AB_NEW)));

        CreatePingCommand cmd = new CreatePingCommand(
                "Drinks", PingCategory.HANGOUT, null, null,
                PingAudienceType.SELECTED_FRIENDS, List.of(FRIEND_B), T0.minusSeconds(30), 30, null
        );

        assertThatThrownBy(() -> service.createPing(CREATOR_ID, cmd))
                .isInstanceOfSatisfying(PingException.class, ex -> {
                    assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE);
                    assertThat(ex.getMessage()).doesNotContain(FRIEND_B.toString());
                });

        when(friendshipRepository.lockActiveFriendshipsForShareOrdered(eq(CREATOR_ID), any()))
                .thenReturn(List.of(new LockedRecipientFriendship(FRIEND_B, F_AB)));
        when(actorAuthorizationService.isSociallyEligible(FRIEND_B)).thenReturn(true, false);
        assertThatThrownBy(() -> service.createPing(CREATOR_ID, cmd))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE)
                );

        when(actorAuthorizationService.isSociallyEligible(FRIEND_B)).thenReturn(true);
        doNothing().doThrow(new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE))
                .when(actorAuthorizationService).requireSociallyEligibleActor(CREATOR_ID);
        assertThatThrownBy(() -> service.createPing(CREATOR_ID, cmd))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE)
                );

        doNothing().when(actorAuthorizationService).requireSociallyEligibleActor(CREATOR_ID);
        when(friendshipRepository.lockActiveFriendshipsForShareOrdered(eq(CREATOR_ID), any()))
                .thenAnswer(inv -> {
                    clock.advance(Duration.ofSeconds(40));
                    return List.of(new LockedRecipientFriendship(FRIEND_B, F_AB));
                });
        assertThatThrownBy(() -> service.createPing(CREATOR_ID, cmd))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.INVALID_PING_SCHEDULE)
                );

        verifyNoInteractions(pingRepository, pingRecipientRepository);
    }

    @Test
    void editPing_usesFreshStateNoOpTerminalAndBackwardClockGuards() {
        PingHeader header = new PingHeader(
                PING_ID, CREATOR_ID, PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE, T0.plusSeconds(3600), null
        );
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(header));

        assertThatThrownBy(() -> service.editPing(OTHER_USER_ID, PING_ID, UpdatePingCommand.noteOnly("x")))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE)
                );
        verify(pingRepository, never()).findByIdForUpdate(any());

        Ping managed = Ping.create(
                PING_ID, CREATOR_ID, "Coffee", PingCategory.COFFEE, "Old Loc", "Fresh Note",
                PingAudienceType.ALL_FRIENDS, null, T0.plusSeconds(3600), null, T0
        );
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(managed));

        clock.setInstant(T0.plusSeconds(60));
        service.editPing(CREATOR_ID, PING_ID, UpdatePingCommand.locationOnly("New Loc"));
        assertThat(managed.getLocationText()).isEqualTo("New Loc");
        assertThat(managed.getNote()).isEqualTo("Fresh Note");
        assertThat(managed.getUpdatedAt()).isEqualTo(T0.plusSeconds(60));
        verify(pingRepository).flush();

        clock.setInstant(T0.plusSeconds(120));
        service.editPing(CREATOR_ID, PING_ID, UpdatePingCommand.locationOnly("New Loc"));
        assertThat(managed.getUpdatedAt()).isEqualTo(T0.plusSeconds(60));

        clock.setInstant(T0.plusSeconds(30));
        assertThatThrownBy(() -> service.editPing(CREATOR_ID, PING_ID, UpdatePingCommand.locationOnly("Regressed")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("updatedAt");

        clock.setInstant(T0.minusSeconds(1));
        assertThatThrownBy(() -> service.editPing(CREATOR_ID, PING_ID, UpdatePingCommand.locationOnly("Pre")))
                .isInstanceOf(IllegalStateException.class);

        clock.setInstant(T0.plusSeconds(3600));
        assertThatThrownBy(() -> service.editPing(CREATOR_ID, PING_ID, UpdatePingCommand.locationOnly("Expired")))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACTIVE)
                );

        doThrow(new PingLockContentionException(new SQLException("busy", "55P03")))
                .when(pingRepository).findByIdForUpdate(PING_ID);
        assertThatThrownBy(() -> service.editPing(CREATOR_ID, PING_ID, UpdatePingCommand.locationOnly("Busy")))
                .isInstanceOf(PingLockContentionException.class);
    }

    @Test
    void cancelPing_requiresExistingAccountOnlySupportsIdempotencyAndRejectsExpiredOrBackwardClock() {
        PingHeader header = new PingHeader(
                PING_ID, CREATOR_ID, PingAudienceType.ALL_FRIENDS, PingStatus.ACTIVE, T0.plusSeconds(3600), null
        );
        when(pingRepository.findScalarHeaderById(PING_ID)).thenReturn(Optional.of(header));

        assertThatThrownBy(() -> service.cancelPing(OTHER_USER_ID, PING_ID))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE)
                );
        verify(pingRepository, never()).findByIdForUpdate(any());

        Ping activePing = Ping.create(
                PING_ID, CREATOR_ID, "Coffee", PingCategory.COFFEE, null, null,
                PingAudienceType.ALL_FRIENDS, null, T0.plusSeconds(3600), null, T0
        );
        when(pingRepository.findByIdForUpdate(PING_ID)).thenReturn(Optional.of(activePing));

        clock.setInstant(T0.plusSeconds(120));
        service.cancelPing(CREATOR_ID, PING_ID);
        assertThat(activePing.getStatus()).isEqualTo(PingStatus.CANCELLED);
        assertThat(activePing.getCancelledAt()).isEqualTo(T0.plusSeconds(120));
        assertThat(activePing.getUpdatedAt()).isEqualTo(T0.plusSeconds(120));
        verify(pingRepository).flush();

        clock.setInstant(T0.plusSeconds(7200));
        service.cancelPing(CREATOR_ID, PING_ID);
        assertThat(activePing.getCancelledAt()).isEqualTo(T0.plusSeconds(120));

        verify(actorAuthorizationService, never()).requireSociallyEligibleActor(any());
        verify(actorAuthorizationService, never()).isSociallyEligible(any());

        doThrow(new CurrentUserNotFoundException()).when(actorAuthorizationService).requireExistingActor(CREATOR_ID);
        assertThatThrownBy(() -> service.cancelPing(CREATOR_ID, PING_ID))
                .isInstanceOf(CurrentUserNotFoundException.class);
    }
}
