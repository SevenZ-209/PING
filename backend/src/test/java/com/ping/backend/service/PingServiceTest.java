package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.UpdatePingCommand;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PingServiceTest {

    private static final UUID ACTOR_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID FRIEND_B = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID FRIEND_C = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID PING_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final Instant FIXED_NOW = Instant.parse("2026-06-01T12:00:00.123456Z");

    @Mock
    private PingTransactionService transactionService;

    private MutableClock clock;
    private PingService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(FIXED_NOW, ZoneOffset.UTC);
        service = new PingService(transactionService, new PingOperationTime(clock));
    }

    @Test
    void createPing_allFriendsNormalizesInputsAndDelegates() {
        Instant startsAtWithNanos = FIXED_NOW.plusSeconds(300).plusNanos(999);
        CreatePingCommand input = new CreatePingCommand(
                " \u00A0Coffee Run\u00A0 ",
                PingCategory.COFFEE,
                " \u00A0District 1\u00A0 ",
                " \u00A0 ",
                PingAudienceType.ALL_FRIENDS,
                null,
                startsAtWithNanos,
                120,
                4
        );
        when(transactionService.createPing(eq(ACTOR_ID), any())).thenReturn(PING_ID);

        UUID result = service.createPing(ACTOR_ID, input);

        assertThat(result).isEqualTo(PING_ID);
        ArgumentCaptor<CreatePingCommand> captor = ArgumentCaptor.forClass(CreatePingCommand.class);
        verify(transactionService).createPing(eq(ACTOR_ID), captor.capture());
        CreatePingCommand forwarded = captor.getValue();
        assertThat(forwarded.title()).isEqualTo("Coffee Run");
        assertThat(forwarded.locationText()).isEqualTo("District 1");
        assertThat(forwarded.note()).isNull();
        assertThat(forwarded.recipientIds()).isNull();
        assertThat(forwarded.startsAt()).isEqualTo(FIXED_NOW.plusSeconds(300));
    }

    @Test
    void createPing_selectedFriendsDefensivelyCopiesAndDelegates() {
        List<UUID> mutableRecipients = new ArrayList<>(List.of(FRIEND_B, FRIEND_C));
        CreatePingCommand input = new CreatePingCommand(
                "Dinner",
                PingCategory.FOOD,
                null,
                "Bring jackets",
                PingAudienceType.SELECTED_FRIENDS,
                mutableRecipients,
                null,
                90,
                null
        );
        mutableRecipients.add(UUID.randomUUID());

        when(transactionService.createPing(eq(ACTOR_ID), any())).thenReturn(PING_ID);

        assertThat(service.createPing(ACTOR_ID, input)).isEqualTo(PING_ID);
        ArgumentCaptor<CreatePingCommand> captor = ArgumentCaptor.forClass(CreatePingCommand.class);
        verify(transactionService).createPing(eq(ACTOR_ID), captor.capture());
        assertThat(captor.getValue().recipientIds()).containsExactly(FRIEND_B, FRIEND_C);
    }

    @Test
    void createPing_rejectsStructuralFailuresWithoutCallingWorker() {
        assertThatNullPointerException().isThrownBy(() -> service.createPing(null, validAllFriends()));
        assertThatNullPointerException().isThrownBy(() -> service.createPing(ACTOR_ID, null));

        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                null, PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, null
        )), PingFailureReason.INVALID_PING_TITLE);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                " \u00A0\t ", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, null
        )), PingFailureReason.INVALID_PING_TITLE);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "a".repeat(81), PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, null
        )), PingFailureReason.INVALID_PING_TITLE);

        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", null, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, null
        )), PingFailureReason.INVALID_REQUEST);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, null, null, null, 30, null
        )), PingFailureReason.INVALID_REQUEST);

        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, "x".repeat(101), null, PingAudienceType.ALL_FRIENDS, null, null, 30, null
        )), PingFailureReason.INVALID_PING_LOCATION);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, "n".repeat(201), PingAudienceType.ALL_FRIENDS, null, null, 30, null
        )), PingFailureReason.INVALID_PING_NOTE);

        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, null, null
        )), PingFailureReason.INVALID_PING_DURATION);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 14, null
        )), PingFailureReason.INVALID_PING_DURATION);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 1441, null
        )), PingFailureReason.INVALID_PING_DURATION);

        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, 1
        )), PingFailureReason.INVALID_PING_CAPACITY);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, 51
        )), PingFailureReason.INVALID_PING_CAPACITY);

        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, List.of(), null, 30, null
        )), PingFailureReason.INVALID_REQUEST);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.ALL_FRIENDS, List.of(FRIEND_B), null, 30, null
        )), PingFailureReason.INVALID_REQUEST);

        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.SELECTED_FRIENDS, null, null, 30, null
        )), PingFailureReason.INVALID_PING_RECIPIENTS);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.SELECTED_FRIENDS, List.of(), null, 30, null
        )), PingFailureReason.INVALID_PING_RECIPIENTS);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.SELECTED_FRIENDS, Collections.singletonList(null), null, 30, null
        )), PingFailureReason.INVALID_PING_RECIPIENTS);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.SELECTED_FRIENDS, List.of(FRIEND_B, FRIEND_B), null, 30, null
        )), PingFailureReason.INVALID_PING_RECIPIENTS);
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.SELECTED_FRIENDS, List.of(ACTOR_ID), null, 30, null
        )), PingFailureReason.INVALID_PING_RECIPIENTS);

        List<UUID> oversized = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            oversized.add(UUID.randomUUID());
        }
        assertReason(() -> service.createPing(ACTOR_ID, new CreatePingCommand(
                "Valid", PingCategory.OTHER, null, null, PingAudienceType.SELECTED_FRIENDS, oversized, null, 30, null
        )), PingFailureReason.INVALID_PING_RECIPIENTS);

        verifyNoInteractions(transactionService);
    }

    @Test
    void editPing_preservesPresenceAwareFieldsAndValidatesErrorsBeforeDelegation() {
        assertThatNullPointerException().isThrownBy(() -> service.editPing(null, PING_ID, UpdatePingCommand.locationOnly("x")));
        assertThatNullPointerException().isThrownBy(() -> service.editPing(ACTOR_ID, null, UpdatePingCommand.locationOnly("x")));
        assertThatNullPointerException().isThrownBy(() -> service.editPing(ACTOR_ID, PING_ID, null));

        assertReason(() -> service.editPing(ACTOR_ID, PING_ID, UpdatePingCommand.empty()), PingFailureReason.INVALID_REQUEST);
        assertReason(() -> service.editPing(ACTOR_ID, PING_ID, UpdatePingCommand.locationOnly("x".repeat(101))), PingFailureReason.INVALID_PING_LOCATION);
        assertReason(() -> service.editPing(ACTOR_ID, PING_ID, UpdatePingCommand.noteOnly("y".repeat(201))), PingFailureReason.INVALID_PING_NOTE);
        verifyNoInteractions(transactionService);

        service.editPing(ACTOR_ID, PING_ID, UpdatePingCommand.locationOnly(" \u00A0 "));
        verify(transactionService).editPing(ACTOR_ID, PING_ID, UpdatePingCommand.locationOnly(null));

        service.editPing(ACTOR_ID, PING_ID, UpdatePingCommand.of(false, null, true, " New note "));
        verify(transactionService).editPing(ACTOR_ID, PING_ID, UpdatePingCommand.noteOnly("New note"));
    }

    @Test
    void cancelPing_delegatesAndPropagatesFailuresUnchanged() {
        assertThatNullPointerException().isThrownBy(() -> service.cancelPing(null, PING_ID));
        assertThatNullPointerException().isThrownBy(() -> service.cancelPing(ACTOR_ID, null));
        verifyNoInteractions(transactionService);

        service.cancelPing(ACTOR_ID, PING_ID);
        verify(transactionService).cancelPing(ACTOR_ID, PING_ID);

        CurrentUserNotFoundException missing = new CurrentUserNotFoundException();
        doThrow(missing).when(transactionService).cancelPing(ACTOR_ID, PING_ID);
        assertThatThrownBy(() -> service.cancelPing(ACTOR_ID, PING_ID)).isSameAs(missing);

        PingLockContentionException busy = new PingLockContentionException(new SQLException("busy", "55P03"));
        doThrow(busy).when(transactionService).cancelPing(ACTOR_ID, PING_ID);
        assertThatThrownBy(() -> service.cancelPing(ACTOR_ID, PING_ID)).isSameAs(busy);
    }

    @Test
    void joinAndLeave_requireTrustedIdsDelegateAndPropagateFailuresUnchanged() {
        assertThatNullPointerException().isThrownBy(() -> service.joinPing(null, PING_ID));
        assertThatNullPointerException().isThrownBy(() -> service.joinPing(ACTOR_ID, null));
        assertThatNullPointerException().isThrownBy(() -> service.leavePing(null, PING_ID));
        assertThatNullPointerException().isThrownBy(() -> service.leavePing(ACTOR_ID, null));
        verifyNoInteractions(transactionService);

        service.joinPing(ACTOR_ID, PING_ID);
        service.leavePing(ACTOR_ID, PING_ID);
        verify(transactionService).joinPing(ACTOR_ID, PING_ID);
        verify(transactionService).leavePing(ACTOR_ID, PING_ID);

        PingException full = new PingException(PingFailureReason.PING_FULL);
        doThrow(full).when(transactionService).joinPing(ACTOR_ID, PING_ID);
        assertThatThrownBy(() -> service.joinPing(ACTOR_ID, PING_ID)).isSameAs(full);

        PingLockContentionException busy = new PingLockContentionException(new SQLException("busy", "55P03"));
        doThrow(busy).when(transactionService).leavePing(ACTOR_ID, PING_ID);
        assertThatThrownBy(() -> service.leavePing(ACTOR_ID, PING_ID)).isSameAs(busy);
    }

    private static CreatePingCommand validAllFriends() {
        return new CreatePingCommand(
                "Coffee", PingCategory.COFFEE, null, null, PingAudienceType.ALL_FRIENDS, null, null, 30, null
        );
    }

    private static void assertReason(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable action,
            PingFailureReason expected
    ) {
        assertThatThrownBy(action)
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason()).isEqualTo(expected)
                );
    }
}
