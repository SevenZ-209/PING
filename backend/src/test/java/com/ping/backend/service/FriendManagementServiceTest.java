package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.exception.RelationshipLockContentionException;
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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class FriendManagementServiceTest {

    private static final UUID ACTOR_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000001"
    );

    private static final UUID OTHER_USER_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000002"
    );

    @Mock
    private FriendManagementTransactionService transactionService;

    private FriendManagementService service;

    @BeforeEach
    void setUp() {
        service = new FriendManagementService(transactionService);
    }

    @Test
    void unfriend_validInputDelegates() {
        service.unfriend(ACTOR_ID, OTHER_USER_ID);

        verify(transactionService).unfriend(ACTOR_ID, OTHER_USER_ID);
    }

    @Test
    void unfriend_nullInputsAreRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.unfriend(null, OTHER_USER_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.unfriend(ACTOR_ID, null))
                .withMessage("otherUserId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void unfriend_selfTargetIsRejectedBeforeDelegation() {
        assertThatThrownBy(() -> service.unfriend(ACTOR_ID, ACTOR_ID))
                .isInstanceOfSatisfying(
                        FriendManagementException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        FriendManagementFailureReason
                                                .SELF_TARGET
                                )
                );

        verifyNoInteractions(transactionService);
    }

    @Test
    void unfriend_businessFailurePropagatesUnchanged() {
        FriendManagementException failure = new FriendManagementException(
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );
        doThrow(failure).when(transactionService)
                .unfriend(ACTOR_ID, OTHER_USER_ID);

        assertThatThrownBy(() -> service.unfriend(ACTOR_ID, OTHER_USER_ID))
                .isSameAs(failure);
    }

    @Test
    void unfriend_lockContentionPropagatesUnchanged() {
        RelationshipLockContentionException failure =
                new RelationshipLockContentionException(
                        new SQLException("controlled contention", "55P03")
                );
        doThrow(failure).when(transactionService)
                .unfriend(ACTOR_ID, OTHER_USER_ID);

        assertThatThrownBy(() -> service.unfriend(ACTOR_ID, OTHER_USER_ID))
                .isSameAs(failure);
    }

    @Test
    void unfriend_persistenceFailurePropagatesUnchanged() {
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("controlled failure");
        doThrow(failure).when(transactionService)
                .unfriend(ACTOR_ID, OTHER_USER_ID);

        assertThatThrownBy(() -> service.unfriend(ACTOR_ID, OTHER_USER_ID))
                .isSameAs(failure);
    }

    @Test
    void block_validInputDelegates() {
        service.block(ACTOR_ID, OTHER_USER_ID);

        verify(transactionService).block(ACTOR_ID, OTHER_USER_ID);
    }

    @Test
    void block_nullInputsAreRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.block(null, OTHER_USER_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.block(ACTOR_ID, null))
                .withMessage("targetId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void block_selfTargetIsRejectedBeforeDelegation() {
        assertReason(
                () -> service.block(ACTOR_ID, ACTOR_ID),
                FriendManagementFailureReason.SELF_TARGET
        );

        verifyNoInteractions(transactionService);
    }

    @Test
    void block_businessFailurePropagatesUnchanged() {
        FriendManagementException failure = new FriendManagementException(
                FriendManagementFailureReason.TARGET_UNAVAILABLE
        );
        doThrow(failure).when(transactionService)
                .block(ACTOR_ID, OTHER_USER_ID);

        assertThatThrownBy(() -> service.block(ACTOR_ID, OTHER_USER_ID))
                .isSameAs(failure);
    }

    @Test
    void block_lockContentionPropagatesUnchanged() {
        RelationshipLockContentionException failure =
                new RelationshipLockContentionException(
                        new SQLException("controlled contention", "55P03")
                );
        doThrow(failure).when(transactionService)
                .block(ACTOR_ID, OTHER_USER_ID);

        assertThatThrownBy(() -> service.block(ACTOR_ID, OTHER_USER_ID))
                .isSameAs(failure);
    }

    @Test
    void unblock_validInputDelegates() {
        service.unblock(ACTOR_ID, OTHER_USER_ID);

        verify(transactionService).unblock(ACTOR_ID, OTHER_USER_ID);
    }

    @Test
    void unblock_nullInputsAreRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.unblock(null, OTHER_USER_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.unblock(ACTOR_ID, null))
                .withMessage("targetId is required");

        verifyNoInteractions(transactionService);
    }

    @Test
    void unblock_selfTargetIsRejectedBeforeDelegation() {
        assertReason(
                () -> service.unblock(ACTOR_ID, ACTOR_ID),
                FriendManagementFailureReason.SELF_TARGET
        );

        verifyNoInteractions(transactionService);
    }

    @Test
    void unblock_persistenceFailurePropagatesUnchanged() {
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("controlled failure");
        doThrow(failure).when(transactionService)
                .unblock(ACTOR_ID, OTHER_USER_ID);

        assertThatThrownBy(() -> service.unblock(ACTOR_ID, OTHER_USER_ID))
                .isSameAs(failure);
    }

    @Test
    void updateVisibility_validInputDelegates() {
        service.updateFriendListVisibility(
                ACTOR_ID,
                FriendListVisibility.PUBLIC
        );

        verify(transactionService).updateFriendListVisibility(
                ACTOR_ID,
                FriendListVisibility.PUBLIC
        );
    }

    @Test
    void updateVisibility_nullInputsAreRejectedBeforeDelegation() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.updateFriendListVisibility(
                        null,
                        FriendListVisibility.PUBLIC
                ))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.updateFriendListVisibility(
                        ACTOR_ID,
                        null
                ))
                .withMessage("visibility is required");

        verifyNoInteractions(transactionService);
    }

    private void assertReason(
            Runnable operation,
            FriendManagementFailureReason expectedReason
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendManagementException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(expectedReason)
                );
    }
}
