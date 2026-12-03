package com.ping.backend.service;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.entity.FriendRequestStatus;
import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.Friendship;
import com.ping.backend.entity.FriendshipEndReason;
import com.ping.backend.entity.UserBlock;
import com.ping.backend.entity.UserBlockId;
import com.ping.backend.entity.UserPair;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.repository.UserProfileRepository;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FriendManagementTransactionServiceTest {

    private static final UUID LOW_USER_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000001"
    );

    private static final UUID HIGH_USER_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000002"
    );

    private static final UUID FRIENDSHIP_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000010"
    );

    private static final UUID REQUEST_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000011"
    );

    private static final UserPair PAIR = UserPair.of(
            LOW_USER_ID,
            HIGH_USER_ID
    );

    private static final Instant CREATED_AT = Instant.parse(
            "2026-01-01T00:00:00Z"
    );

    private static final Instant PRECISE_NOW = Instant.parse(
            "2026-01-02T00:00:00.123456789Z"
    );

    private static final Instant NOW = PRECISE_NOW.truncatedTo(
            ChronoUnit.MICROS
    );

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    @Mock
    private FriendshipRepository friendshipRepository;

    @Mock
    private FriendRequestRepository friendRequestRepository;

    @Mock
    private UserBlockRepository userBlockRepository;

    @Mock
    private RelationshipAdvisoryLock advisoryLock;

    @Mock
    private Clock clock;

    private FriendManagementTransactionService service;

    @BeforeEach
    void setUp() {
        service = new FriendManagementTransactionService(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                friendRequestRepository,
                userBlockRepository,
                advisoryLock,
                clock
        );
    }

    @Test
    void updateVisibility_locksProfileThenUsesClockAndFlushes() {
        User actor = user(LOW_USER_ID, true);
        UserProfile profile = UserProfile.create(
                LOW_USER_ID,
                "visibility_user",
                CREATED_AT
        );
        when(userRepository.findById(LOW_USER_ID))
                .thenReturn(Optional.of(actor));
        when(userProfileRepository.findByIdForUpdate(LOW_USER_ID))
                .thenReturn(Optional.of(profile));
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.updateFriendListVisibility(
                LOW_USER_ID,
                FriendListVisibility.PUBLIC
        );

        InOrder order = inOrder(
                userRepository,
                userProfileRepository,
                clock
        );
        order.verify(userRepository).findById(LOW_USER_ID);
        order.verify(userProfileRepository)
                .findByIdForUpdate(LOW_USER_ID);
        order.verify(clock).instant();
        order.verify(userProfileRepository).flush();
        assertThat(profile.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.PUBLIC);
        assertThat(profile.getUpdatedAt()).isEqualTo(NOW);
        verifyNoInteractions(advisoryLock);
    }

    @Test
    void updateVisibility_unchangedIsNoOpAfterProfileLock() {
        User actor = user(LOW_USER_ID, true);
        UserProfile profile = UserProfile.create(
                LOW_USER_ID,
                "visibility_noop",
                CREATED_AT
        );
        when(userRepository.findById(LOW_USER_ID))
                .thenReturn(Optional.of(actor));
        when(userProfileRepository.findByIdForUpdate(LOW_USER_ID))
                .thenReturn(Optional.of(profile));

        service.updateFriendListVisibility(
                LOW_USER_ID,
                FriendListVisibility.PRIVATE
        );

        assertThat(profile.getUpdatedAt()).isEqualTo(CREATED_AT);
        verifyNoInteractions(clock, advisoryLock);
        verify(userProfileRepository, never()).flush();
    }

    @Test
    void updateVisibility_requiresVerifiedOnboardedActor() {
        when(userRepository.findById(LOW_USER_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(user(LOW_USER_ID, false)))
                .thenReturn(Optional.of(user(LOW_USER_ID, true)));
        when(userProfileRepository.findByIdForUpdate(LOW_USER_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.updateFriendListVisibility(
                        LOW_USER_ID,
                        FriendListVisibility.PUBLIC
                ),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertReason(
                () -> service.updateFriendListVisibility(
                        LOW_USER_ID,
                        FriendListVisibility.PUBLIC
                ),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertReason(
                () -> service.updateFriendListVisibility(
                        LOW_USER_ID,
                        FriendListVisibility.PUBLIC
                ),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verifyNoInteractions(clock, advisoryLock);
    }

    @Test
    void unfriend_lowParticipantUsesApprovedOrderAndEndsFriendship() {
        Friendship friendship = friendship();
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(true);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.of(friendship));
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.unfriend(LOW_USER_ID, HIGH_USER_ID);

        InOrder order = inOrder(
                advisoryLock,
                userRepository,
                friendshipRepository,
                clock
        );
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(userRepository).existsById(LOW_USER_ID);
        order.verify(friendshipRepository).findActiveByPair(PAIR);
        order.verify(clock).instant();
        order.verify(friendshipRepository).flush();

        assertEnded(friendship, LOW_USER_ID);
        verifyNoMoreInteractions(userRepository);
    }

    @Test
    void unfriend_highParticipantCanEndSameCanonicalFriendship() {
        Friendship friendship = friendship();
        when(userRepository.existsById(HIGH_USER_ID)).thenReturn(true);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.of(friendship));
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.unfriend(HIGH_USER_ID, LOW_USER_ID);

        assertEnded(friendship, HIGH_USER_ID);
        verify(friendshipRepository).flush();
        verifyNoMoreInteractions(userRepository);
    }

    @Test
    void unfriend_nullInputsAreRejectedBeforeLocking() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.unfriend(null, HIGH_USER_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.unfriend(LOW_USER_ID, null))
                .withMessage("otherUserId is required");

        verifyNoInteractions(advisoryLock);
    }

    @Test
    void unfriend_selfTargetIsRejectedBeforeLocking() {
        assertReason(
                () -> service.unfriend(LOW_USER_ID, LOW_USER_ID),
                FriendManagementFailureReason.SELF_TARGET
        );

        verifyNoInteractions(advisoryLock);
    }

    @Test
    void unfriend_missingActorFailsAfterLockWithoutRelationshipRead() {
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(false);

        assertReason(
                () -> service.unfriend(LOW_USER_ID, HIGH_USER_ID),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );

        InOrder order = inOrder(advisoryLock, userRepository);
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(userRepository).existsById(LOW_USER_ID);
        verifyNoInteractions(friendshipRepository, clock);
    }

    @Test
    void unfriend_missingActiveFriendshipIsIdempotentWithoutClockOrFlush() {
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(true);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.empty());

        service.unfriend(LOW_USER_ID, HIGH_USER_ID);

        verify(advisoryLock).acquire(PAIR);
        verify(userRepository).existsById(LOW_USER_ID);
        verify(friendshipRepository).findActiveByPair(PAIR);
        verify(friendshipRepository, never()).flush();
        verifyNoInteractions(clock);
        verifyNoMoreInteractions(userRepository);
    }

    @Test
    void unfriend_lockContentionPreventsStateReadsAndMutation() {
        RelationshipLockContentionException failure =
                new RelationshipLockContentionException(
                        new SQLException("controlled contention", "55P03")
                );
        doThrow(failure).when(advisoryLock).acquire(PAIR);

        assertThatThrownBy(() ->
                service.unfriend(LOW_USER_ID, HIGH_USER_ID)
        ).isSameAs(failure);

        verifyNoInteractions(userRepository, friendshipRepository, clock);
    }

    @Test
    void unfriend_flushFailurePropagatesAfterManagedMutation() {
        Friendship friendship = friendship();
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("controlled failure");
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(true);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.of(friendship));
        when(clock.instant()).thenReturn(PRECISE_NOW);
        doThrow(failure).when(friendshipRepository).flush();

        assertThatThrownBy(() ->
                service.unfriend(LOW_USER_ID, HIGH_USER_ID)
        ).isSameAs(failure);

        assertEnded(friendship, LOW_USER_ID);
    }

    @Test
    void block_strangerUsesApprovedOrderAndPersistsDirectionalBlock() {
        stubExistingUsers();
        when(userBlockRepository.existsById(forwardBlockId()))
                .thenReturn(false);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.empty());
        when(friendRequestRepository.findPendingByPair(PAIR))
                .thenReturn(Optional.empty());
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.block(LOW_USER_ID, HIGH_USER_ID);

        ArgumentCaptor<UserBlock> blockCaptor =
                ArgumentCaptor.forClass(UserBlock.class);
        InOrder order = inOrder(
                advisoryLock,
                userRepository,
                userBlockRepository,
                friendshipRepository,
                friendRequestRepository,
                clock
        );
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(userRepository).existsById(LOW_USER_ID);
        order.verify(userRepository).existsById(HIGH_USER_ID);
        order.verify(userBlockRepository).existsById(forwardBlockId());
        order.verify(friendshipRepository).findActiveByPair(PAIR);
        order.verify(friendRequestRepository).findPendingByPair(PAIR);
        order.verify(clock).instant();
        order.verify(userBlockRepository).persist(blockCaptor.capture());
        order.verify(userBlockRepository).flush();

        assertThat(blockCaptor.getValue().getId())
                .isEqualTo(forwardBlockId());
        assertThat(blockCaptor.getValue().getCreatedAt()).isEqualTo(NOW);
    }

    @Test
    void block_endsFriendshipAndPendingRequestWithSharedTimestamp() {
        Friendship friendship = friendship();
        FriendRequest request = FriendRequest.create(
                REQUEST_ID,
                HIGH_USER_ID,
                LOW_USER_ID,
                CREATED_AT
        );
        stubExistingUsers();
        when(userBlockRepository.existsById(forwardBlockId()))
                .thenReturn(false);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.of(friendship));
        when(friendRequestRepository.findPendingByPair(PAIR))
                .thenReturn(Optional.of(request));
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.block(LOW_USER_ID, HIGH_USER_ID);

        assertThat(friendship.getEndedAt()).isEqualTo(NOW);
        assertThat(friendship.getEndedBy()).isEqualTo(LOW_USER_ID);
        assertThat(friendship.getEndReason())
                .isEqualTo(FriendshipEndReason.BLOCKED);
        assertThat(request.getStatus()).isEqualTo(FriendRequestStatus.BLOCKED);
        assertThat(request.getResolvedAt()).isEqualTo(NOW);
        verify(clock).instant();
        verify(userBlockRepository).flush();
    }

    @Test
    void block_reverseDirectionDoesNotPreventOutgoingBlock() {
        stubExistingUsers();
        when(userBlockRepository.existsById(forwardBlockId()))
                .thenReturn(false);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.empty());
        when(friendRequestRepository.findPendingByPair(PAIR))
                .thenReturn(Optional.empty());
        when(clock.instant()).thenReturn(PRECISE_NOW);

        service.block(LOW_USER_ID, HIGH_USER_ID);

        ArgumentCaptor<UserBlock> blockCaptor =
                ArgumentCaptor.forClass(UserBlock.class);
        verify(userBlockRepository).persist(blockCaptor.capture());
        assertThat(blockCaptor.getValue().getId())
                .isEqualTo(forwardBlockId());
        verify(userBlockRepository, never()).existsEitherDirection(
                LOW_USER_ID,
                HIGH_USER_ID
        );
    }

    @Test
    void block_existingOutgoingBlockIsIdempotentWithoutClockOrFlush() {
        stubExistingUsers();
        when(userBlockRepository.existsById(forwardBlockId()))
                .thenReturn(true);

        service.block(LOW_USER_ID, HIGH_USER_ID);

        verify(userBlockRepository).existsById(forwardBlockId());
        verify(userBlockRepository, never()).persist(org.mockito.ArgumentMatchers.any());
        verify(userBlockRepository, never()).flush();
        verifyNoInteractions(friendshipRepository, friendRequestRepository, clock);
    }

    @Test
    void block_missingActorFailsBeforeTargetAndRelationshipReads() {
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(false);

        assertReason(
                () -> service.block(LOW_USER_ID, HIGH_USER_ID),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verify(userRepository, never()).existsById(HIGH_USER_ID);
        verifyNoInteractions(
                friendshipRepository,
                friendRequestRepository,
                userBlockRepository,
                clock
        );
    }

    @Test
    void block_missingTargetUsesTargetUnavailable() {
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(true);
        when(userRepository.existsById(HIGH_USER_ID)).thenReturn(false);

        assertReason(
                () -> service.block(LOW_USER_ID, HIGH_USER_ID),
                FriendManagementFailureReason.TARGET_UNAVAILABLE
        );

        verifyNoInteractions(
                friendshipRepository,
                friendRequestRepository,
                userBlockRepository,
                clock
        );
    }

    @Test
    void block_defensiveValidationOccursBeforeLocking() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.block(null, HIGH_USER_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.block(LOW_USER_ID, null))
                .withMessage("targetId is required");
        assertReason(
                () -> service.block(LOW_USER_ID, LOW_USER_ID),
                FriendManagementFailureReason.SELF_TARGET
        );

        verifyNoInteractions(advisoryLock);
    }

    @Test
    void block_lockContentionPreventsStateReadsAndMutation() {
        RelationshipLockContentionException failure =
                new RelationshipLockContentionException(
                        new SQLException("controlled contention", "55P03")
                );
        doThrow(failure).when(advisoryLock).acquire(PAIR);

        assertThatThrownBy(() -> service.block(LOW_USER_ID, HIGH_USER_ID))
                .isSameAs(failure);

        verifyNoInteractions(
                userRepository,
                friendshipRepository,
                friendRequestRepository,
                userBlockRepository,
                clock
        );
    }

    @Test
    void block_flushFailurePropagatesAfterMutations() {
        Friendship friendship = friendship();
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("controlled failure");
        stubExistingUsers();
        when(userBlockRepository.existsById(forwardBlockId()))
                .thenReturn(false);
        when(friendshipRepository.findActiveByPair(PAIR))
                .thenReturn(Optional.of(friendship));
        when(friendRequestRepository.findPendingByPair(PAIR))
                .thenReturn(Optional.empty());
        when(clock.instant()).thenReturn(PRECISE_NOW);
        doThrow(failure).when(userBlockRepository).flush();

        assertThatThrownBy(() -> service.block(LOW_USER_ID, HIGH_USER_ID))
                .isSameAs(failure);

        assertThat(friendship.getEndReason())
                .isEqualTo(FriendshipEndReason.BLOCKED);
    }

    @Test
    void unblock_deletesExactManagedOutgoingBlockAndFlushes() {
        UserBlock block = UserBlock.create(
                LOW_USER_ID,
                HIGH_USER_ID,
                CREATED_AT
        );
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(true);
        when(userBlockRepository.findById(forwardBlockId()))
                .thenReturn(Optional.of(block));

        service.unblock(LOW_USER_ID, HIGH_USER_ID);

        InOrder order = inOrder(
                advisoryLock,
                userRepository,
                userBlockRepository
        );
        order.verify(advisoryLock).acquire(PAIR);
        order.verify(userRepository).existsById(LOW_USER_ID);
        order.verify(userBlockRepository).findById(forwardBlockId());
        order.verify(userBlockRepository).delete(block);
        order.verify(userBlockRepository).flush();
        verify(userRepository, never()).existsById(HIGH_USER_ID);
        verifyNoInteractions(clock);
    }

    @Test
    void unblock_missingOutgoingBlockIsIdempotentWithoutDeleteOrFlush() {
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(true);
        when(userBlockRepository.findById(forwardBlockId()))
                .thenReturn(Optional.empty());

        service.unblock(LOW_USER_ID, HIGH_USER_ID);

        verify(userBlockRepository, never()).delete(org.mockito.ArgumentMatchers.any());
        verify(userBlockRepository, never()).flush();
        verify(userRepository, never()).existsById(HIGH_USER_ID);
        verifyNoInteractions(clock);
    }

    @Test
    void unblock_defensiveValidationOccursBeforeLocking() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.unblock(null, HIGH_USER_ID))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.unblock(LOW_USER_ID, null))
                .withMessage("targetId is required");
        assertReason(
                () -> service.unblock(LOW_USER_ID, LOW_USER_ID),
                FriendManagementFailureReason.SELF_TARGET
        );

        verifyNoInteractions(advisoryLock);
    }

    @Test
    void unblock_missingActorFailsBeforeBlockLookup() {
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(false);

        assertReason(
                () -> service.unblock(LOW_USER_ID, HIGH_USER_ID),
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verifyNoInteractions(userBlockRepository, clock);
    }

    private Friendship friendship() {
        return Friendship.create(
                FRIENDSHIP_ID,
                LOW_USER_ID,
                HIGH_USER_ID,
                CREATED_AT
        );
    }

    private User user(UUID userId, boolean verified) {
        return new User(
                userId,
                userId + "@example.com",
                "hash",
                "Test User",
                CREATED_AT,
                CREATED_AT,
                verified ? CREATED_AT : null
        );
    }

    private void stubExistingUsers() {
        when(userRepository.existsById(LOW_USER_ID)).thenReturn(true);
        when(userRepository.existsById(HIGH_USER_ID)).thenReturn(true);
    }

    private UserBlockId forwardBlockId() {
        return new UserBlockId(LOW_USER_ID, HIGH_USER_ID);
    }

    private void assertEnded(Friendship friendship, UUID endedBy) {
        assertThat(friendship.getId()).isEqualTo(FRIENDSHIP_ID);
        assertThat(friendship.getUserLowId()).isEqualTo(PAIR.lowId());
        assertThat(friendship.getUserHighId()).isEqualTo(PAIR.highId());
        assertThat(friendship.getCreatedAt()).isEqualTo(CREATED_AT);
        assertThat(friendship.getEndedAt()).isEqualTo(NOW);
        assertThat(friendship.getEndedBy()).isEqualTo(endedBy);
        assertThat(friendship.getEndReason())
                .isEqualTo(FriendshipEndReason.UNFRIENDED);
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
