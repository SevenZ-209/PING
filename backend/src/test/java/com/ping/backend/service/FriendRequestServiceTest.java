package com.ping.backend.service;

import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FriendRequestServiceTest {

    private static final UUID ACTOR_ID = UUID.randomUUID();

    private static final UUID RECIPIENT_ID = UUID.randomUUID();

    private static final UUID REQUEST_ID = UUID.randomUUID();

    @Mock
    private FriendRequestTransactionService transactionService;

    private FriendRequestService service;

    @BeforeEach
    void setUp() {
        service = new FriendRequestService(transactionService);
    }

    @Test
    void send_validInputDelegatesAndReturnsRequestId() {
        UUID requestId = UUID.randomUUID();
        when(transactionService.send(ACTOR_ID, RECIPIENT_ID))
                .thenReturn(requestId);

        assertThat(service.send(ACTOR_ID, RECIPIENT_ID))
                .isEqualTo(requestId);

        verify(transactionService).send(ACTOR_ID, RECIPIENT_ID);
    }

    @Test
    void send_nullActorIsRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.send(null, RECIPIENT_ID))
                .withMessage("actorId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void send_nullRecipientIsRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.send(ACTOR_ID, null))
                .withMessage("recipientId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void send_selfRequestIsRejectedBeforeDelegation() {
        assertThatThrownBy(() -> service.send(ACTOR_ID, ACTOR_ID))
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        FriendRequestFailureReason.SELF_REQUEST
                                )
                );

        verifyNoInteractions(transactionService);
    }

    @Test
    void send_knownPendingPairConflictIsTranslatedWithCause() {
        DataIntegrityViolationException failure = pendingPairConflict(
                "23505",
                "uq_friend_requests_pending_pair"
        );
        when(transactionService.send(ACTOR_ID, RECIPIENT_ID))
                .thenThrow(failure);

        assertThatThrownBy(() -> service.send(ACTOR_ID, RECIPIENT_ID))
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> {
                            assertThat(exception.getReason()).isEqualTo(
                                    FriendRequestFailureReason
                                            .PENDING_REQUEST_EXISTS
                            );
                            assertThat(exception.getCause()).isSameAs(failure);
                        }
                );
    }

    @Test
    void send_wrongConstraintIsNotTranslated() {
        DataIntegrityViolationException failure = pendingPairConflict(
                "23505",
                "some_other_constraint"
        );
        when(transactionService.send(ACTOR_ID, RECIPIENT_ID))
                .thenThrow(failure);

        assertThatThrownBy(() -> service.send(ACTOR_ID, RECIPIENT_ID))
                .isSameAs(failure);
    }

    @Test
    void send_wrongSqlStateIsNotTranslated() {
        DataIntegrityViolationException failure = pendingPairConflict(
                "23503",
                "uq_friend_requests_pending_pair"
        );
        when(transactionService.send(ACTOR_ID, RECIPIENT_ID))
                .thenThrow(failure);

        assertThatThrownBy(() -> service.send(ACTOR_ID, RECIPIENT_ID))
                .isSameAs(failure);
    }

    @Test
    void send_unrelatedRuntimeFailurePropagates() {
        IllegalStateException failure = new IllegalStateException("failure");
        when(transactionService.send(ACTOR_ID, RECIPIENT_ID))
                .thenThrow(failure);

        assertThatThrownBy(() -> service.send(ACTOR_ID, RECIPIENT_ID))
                .isSameAs(failure);
    }

    @Test
    void accept_validInputDelegatesAndReturnsFriendshipId() {
        UUID friendshipId = UUID.randomUUID();
        when(transactionService.accept(ACTOR_ID, REQUEST_ID))
                .thenReturn(friendshipId);

        assertThat(service.accept(ACTOR_ID, REQUEST_ID))
                .isEqualTo(friendshipId);

        verify(transactionService).accept(ACTOR_ID, REQUEST_ID);
    }

    @Test
    void accept_nullInputsAreRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.accept(null, REQUEST_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.accept(ACTOR_ID, null))
                .withMessage("requestId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void accept_knownActiveFriendshipConflictIsTranslatedWithCause() {
        DataIntegrityViolationException failure = constraintConflict(
                "23505",
                "uq_friendships_active_pair"
        );
        when(transactionService.accept(ACTOR_ID, REQUEST_ID))
                .thenThrow(failure);

        assertThatThrownBy(() -> service.accept(ACTOR_ID, REQUEST_ID))
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> {
                            assertThat(exception.getReason()).isEqualTo(
                                    FriendRequestFailureReason.ALREADY_FRIENDS
                            );
                            assertThat(exception.getCause()).isSameAs(failure);
                        }
                );
    }

    @Test
    void accept_wrongConstraintIsNotTranslated() {
        DataIntegrityViolationException wrongConstraint = constraintConflict(
                "23505",
                "some_other_constraint"
        );
        when(transactionService.accept(ACTOR_ID, REQUEST_ID))
                .thenThrow(wrongConstraint);

        assertThatThrownBy(() -> service.accept(ACTOR_ID, REQUEST_ID))
                .isSameAs(wrongConstraint);
    }

    @Test
    void accept_wrongSqlStateIsNotTranslated() {
        DataIntegrityViolationException wrongState = constraintConflict(
                "23503",
                "uq_friendships_active_pair"
        );
        when(transactionService.accept(ACTOR_ID, REQUEST_ID))
                .thenThrow(wrongState);

        assertThatThrownBy(() -> service.accept(ACTOR_ID, REQUEST_ID))
                .isSameAs(wrongState);
    }

    @Test
    void accept_unrelatedRuntimeFailurePropagates() {
        IllegalStateException failure = new IllegalStateException("failure");
        when(transactionService.accept(ACTOR_ID, REQUEST_ID))
                .thenThrow(failure);

        assertThatThrownBy(() -> service.accept(ACTOR_ID, REQUEST_ID))
                .isSameAs(failure);
    }

    @Test
    void decline_validInputDelegates() {
        service.decline(ACTOR_ID, REQUEST_ID);

        verify(transactionService).decline(ACTOR_ID, REQUEST_ID);
    }

    @Test
    void decline_nullInputsAreRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.decline(null, REQUEST_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.decline(ACTOR_ID, null))
                .withMessage("requestId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void decline_failurePropagatesUnchanged() {
        FriendRequestException failure = new FriendRequestException(
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );
        org.mockito.Mockito.doThrow(failure)
                .when(transactionService).decline(ACTOR_ID, REQUEST_ID);

        assertThatThrownBy(() -> service.decline(ACTOR_ID, REQUEST_ID))
                .isSameAs(failure);
    }

    @Test
    void cancel_validInputDelegates() {
        service.cancel(ACTOR_ID, REQUEST_ID);

        verify(transactionService).cancel(ACTOR_ID, REQUEST_ID);
    }

    @Test
    void cancel_nullInputsAreRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.cancel(null, REQUEST_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.cancel(ACTOR_ID, null))
                .withMessage("requestId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void cancel_failurePropagatesUnchanged() {
        IllegalStateException failure = new IllegalStateException("failure");
        org.mockito.Mockito.doThrow(failure)
                .when(transactionService).cancel(ACTOR_ID, REQUEST_ID);

        assertThatThrownBy(() -> service.cancel(ACTOR_ID, REQUEST_ID))
                .isSameAs(failure);
    }

    private DataIntegrityViolationException pendingPairConflict(
            String sqlState,
            String constraintName
    ) {
        return constraintConflict(sqlState, constraintName);
    }

    private DataIntegrityViolationException constraintConflict(
            String sqlState,
            String constraintName
    ) {
        SQLException sqlException = new SQLException(
                "simulated constraint failure",
                sqlState
        );
        ConstraintViolationException violation =
                new ConstraintViolationException(
                        "constraint failure",
                        sqlException,
                        constraintName
                );

        return new DataIntegrityViolationException(
                "persistence failure",
                violation
        );
    }
}
