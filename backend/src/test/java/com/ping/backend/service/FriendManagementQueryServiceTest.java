package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserPair;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.BlockedUserSummary;
import com.ping.backend.service.model.FriendSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FriendManagementQueryServiceTest {

    private static final Instant NOW = Instant.parse(
            "2026-02-03T00:00:00Z"
    );
    private static final UUID ACTOR_ID = uuid(1);
    private static final UUID FIRST_ID = uuid(2);
    private static final UUID SECOND_ID = uuid(3);
    private static final Pageable PAGEABLE = PageRequest.of(0, 2);

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    @Mock
    private FriendshipRepository friendshipRepository;

    @Mock
    private UserBlockRepository userBlockRepository;

    private FriendManagementQueryService service;

    @BeforeEach
    void setUp() {
        service = new FriendManagementQueryService(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                userBlockRepository
        );
    }

    @Test
    void getOwnFriends_requiresExistingVerifiedOnboardedActor() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, true, "Actor")));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(true);
        when(friendshipRepository.findActiveFriendUserIdsWithProfile(
                ACTOR_ID, PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));

        Slice<FriendSummary> result = service.getOwnFriends(
                ACTOR_ID, PAGEABLE
        );

        assertThat(result).isEmpty();
        verify(userRepository, never()).findAllById(any());
        verify(userProfileRepository, never()).findAllById(any());
    }

    @Test
    void getOwnFriends_rejectsMissingUnverifiedAndNonOnboardedActors() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(user(ACTOR_ID, false, "Actor")))
                .thenReturn(Optional.of(user(ACTOR_ID, true, "Actor")));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(false);

        assertIneligible(() -> service.getOwnFriends(ACTOR_ID, PAGEABLE));
        assertIneligible(() -> service.getOwnFriends(ACTOR_ID, PAGEABLE));
        assertIneligible(() -> service.getOwnFriends(ACTOR_ID, PAGEABLE));

        verifyNoInteractions(friendshipRepository, userBlockRepository);
    }

    @Test
    void getOwnFriends_batchEnrichesAndRestoresPageOrdering() {
        eligibleFriendActor();
        when(friendshipRepository.findActiveFriendUserIdsWithProfile(
                ACTOR_ID, PAGEABLE
        )).thenReturn(new SliceImpl<>(
                List.of(SECOND_ID, FIRST_ID), PAGEABLE, true
        ));
        User firstUser = user(FIRST_ID, true, "First Display");
        User secondUser = user(SECOND_ID, true, "Second Display");
        UserProfile firstProfile = profile(FIRST_ID, "first_user", null);
        UserProfile secondProfile = profile(
                SECOND_ID, "second_user", "avatars/second"
        );
        when(userRepository.findAllById(List.of(SECOND_ID, FIRST_ID)))
                .thenReturn(List.of(firstUser, secondUser));
        when(userProfileRepository.findAllById(
                List.of(SECOND_ID, FIRST_ID)
        )).thenReturn(List.of(firstProfile, secondProfile));

        Slice<FriendSummary> result = service.getOwnFriends(
                ACTOR_ID, PAGEABLE
        );

        assertThat(result.getContent()).containsExactly(
                new FriendSummary(
                        SECOND_ID,
                        "second_user",
                        "Second Display",
                        "avatars/second"
                ),
                new FriendSummary(
                        FIRST_ID,
                        "first_user",
                        "First Display",
                        null
                )
        );
        assertThat(result.getPageable()).isEqualTo(PAGEABLE);
        assertThat(result.hasNext()).isTrue();
    }

    @Test
    void getOwnFriends_missingRequiredBatchDataFailsInvariant() {
        eligibleFriendActor();
        when(friendshipRepository.findActiveFriendUserIdsWithProfile(
                ACTOR_ID, PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(FIRST_ID), PAGEABLE, false));
        when(userRepository.findAllById(List.of(FIRST_ID)))
                .thenReturn(List.of(user(FIRST_ID, true, "Friend")));
        when(userProfileRepository.findAllById(List.of(FIRST_ID)))
                .thenReturn(List.of());

        assertThatThrownBy(() -> service.getOwnFriends(ACTOR_ID, PAGEABLE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("profile is missing")
                .hasMessageContaining(FIRST_ID.toString());
    }

    @Test
    void getOwnBlockedUsers_requiresOnlyExistingActor() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
        when(userBlockRepository.findBlockedUserIds(ACTOR_ID, PAGEABLE))
                .thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));

        Slice<BlockedUserSummary> result = service.getOwnBlockedUsers(
                ACTOR_ID, PAGEABLE
        );

        assertThat(result).isEmpty();
        verify(userRepository, never()).findById(any());
        verify(userProfileRepository, never()).existsById(any());
        verify(userRepository, never()).findAllById(any());
        verify(userProfileRepository, never()).findAllById(any());
    }

    @Test
    void getOwnBlockedUsers_missingActorFailsEligibility() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        assertIneligible(() -> service.getOwnBlockedUsers(
                ACTOR_ID, PAGEABLE
        ));

        verifyNoInteractions(friendshipRepository, userBlockRepository);
    }

    @Test
    void getOwnBlockedUsers_preservesOrderAndMissingProfileEntry() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
        when(userBlockRepository.findBlockedUserIds(ACTOR_ID, PAGEABLE))
                .thenReturn(new SliceImpl<>(
                        List.of(SECOND_ID, FIRST_ID), PAGEABLE, true
                ));
        when(userRepository.findAllById(List.of(SECOND_ID, FIRST_ID)))
                .thenReturn(List.of(
                        user(FIRST_ID, false, "First Display"),
                        user(SECOND_ID, false, "Second Display")
                ));
        when(userProfileRepository.findAllById(
                List.of(SECOND_ID, FIRST_ID)
        )).thenReturn(List.of(profile(
                FIRST_ID, "first_blocked", "avatars/first"
        )));

        Slice<BlockedUserSummary> result = service.getOwnBlockedUsers(
                ACTOR_ID, PAGEABLE
        );

        assertThat(result.getContent()).containsExactly(
                new BlockedUserSummary(
                        SECOND_ID, null, "Second Display", null
                ),
                new BlockedUserSummary(
                        FIRST_ID,
                        "first_blocked",
                        "First Display",
                        "avatars/first"
                )
        );
        assertThat(result.hasNext()).isTrue();
    }

    @Test
    void invalidPaginationIsRejectedBeforeDatabaseQueries() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.getOwnFriends(null, PAGEABLE))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.getOwnBlockedUsers(ACTOR_ID, null))
                .withMessage("pageable is required");
        assertThatThrownBy(() -> service.getOwnFriends(
                ACTOR_ID, Pageable.unpaged()
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.getOwnBlockedUsers(
                ACTOR_ID,
                PageRequest.of(0, 2, Sort.by("createdAt"))
        )).isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                userBlockRepository
        );
    }

    @Test
    void getFriendList_ownerBypassesVisibilityAndUsesOwnQuery() {
        User actor = user(ACTOR_ID, true, "Actor");
        UserProfile privateProfile = profile(
                ACTOR_ID, "private_owner", null
        );
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(actor));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(privateProfile));
        when(friendshipRepository.findActiveFriendUserIdsWithProfile(
                ACTOR_ID, PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));

        assertThat(service.getFriendList(
                ACTOR_ID, ACTOR_ID, PAGEABLE
        )).isEmpty();

        verifyNoInteractions(userBlockRepository);
        verify(friendshipRepository, never())
                .findVisibleActiveFriendUserIds(any(), any(), any());
    }

    @Test
    void getFriendList_appliesVisibilityMatrix() {
        UUID ownerId = FIRST_ID;
        User viewer = user(ACTOR_ID, true, "Viewer");
        User owner = user(ownerId, true, "Owner");
        UserProfile viewerProfile = profile(
                ACTOR_ID, "matrix_viewer", null
        );
        UserProfile ownerProfile = profile(
                ownerId, "matrix_owner", null
        );
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(viewer));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(viewerProfile));
        when(userRepository.findById(ownerId))
                .thenReturn(Optional.of(owner));
        when(userProfileRepository.findById(ownerId))
                .thenReturn(Optional.of(ownerProfile));
        when(userBlockRepository.existsEitherDirection(ACTOR_ID, ownerId))
                .thenReturn(false);

        assertReason(
                () -> service.getFriendList(ACTOR_ID, ownerId, PAGEABLE),
                FriendManagementFailureReason.FRIEND_LIST_NOT_ACCESSIBLE
        );

        ownerProfile.updateFriendListVisibility(
                FriendListVisibility.FRIENDS_ONLY,
                NOW
        );
        when(friendshipRepository.existsActiveByPair(
                UserPair.of(ACTOR_ID, ownerId)
        )).thenReturn(false, true);
        assertReason(
                () -> service.getFriendList(ACTOR_ID, ownerId, PAGEABLE),
                FriendManagementFailureReason.FRIEND_LIST_NOT_ACCESSIBLE
        );
        when(friendshipRepository.findVisibleActiveFriendUserIds(
                ownerId, ACTOR_ID, PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));
        assertThat(service.getFriendList(
                ACTOR_ID, ownerId, PAGEABLE
        )).isEmpty();

        ownerProfile.updateFriendListVisibility(
                FriendListVisibility.PUBLIC,
                NOW
        );
        assertThat(service.getFriendList(
                ACTOR_ID, ownerId, PAGEABLE
        )).isEmpty();
    }

    @Test
    void getFriendList_blockAndUnavailableOwnerUseNonLeakingFailure() {
        UUID ownerId = FIRST_ID;
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, true, "Viewer")));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(profile(
                        ACTOR_ID, "failure_viewer", null
                )));
        when(userRepository.findById(ownerId))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(user(ownerId, true, "Owner")));
        when(userProfileRepository.findById(ownerId))
                .thenReturn(Optional.of(profile(
                        ownerId, "failure_owner", null
                )));
        when(userBlockRepository.existsEitherDirection(ACTOR_ID, ownerId))
                .thenReturn(true);

        assertReason(
                () -> service.getFriendList(ACTOR_ID, ownerId, PAGEABLE),
                FriendManagementFailureReason.FRIEND_LIST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> service.getFriendList(ACTOR_ID, ownerId, PAGEABLE),
                FriendManagementFailureReason.FRIEND_LIST_NOT_ACCESSIBLE
        );
    }

    @Test
    void getFriendList_ineligibleViewerUsesActorFailure() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, false, "Viewer")));

        assertIneligible(() -> service.getFriendList(
                ACTOR_ID, FIRST_ID, PAGEABLE
        ));

        verify(userRepository, never()).findById(FIRST_ID);
    }

    @Test
    void getFriendCount_distinguishesRawFilteredHiddenAndZero() {
        User viewer = user(ACTOR_ID, true, "Viewer");
        UserProfile viewerProfile = profile(
                ACTOR_ID, "count_unit_viewer", null
        );
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(viewer));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(viewerProfile));
        when(friendshipRepository.countActiveForUser(ACTOR_ID))
                .thenReturn(4L);

        assertThat(service.getFriendCount(ACTOR_ID, ACTOR_ID))
                .isEqualTo(OptionalLong.of(4L));

        UUID ownerId = FIRST_ID;
        when(userRepository.findById(ownerId))
                .thenReturn(Optional.of(user(ownerId, true, "Owner")));
        when(userProfileRepository.findById(ownerId))
                .thenReturn(Optional.of(profile(
                        ownerId, "count_unit_owner", null
                )));
        when(userBlockRepository.existsEitherDirection(ACTOR_ID, ownerId))
                .thenReturn(false);
        when(friendshipRepository.existsActiveByPair(
                UserPair.of(ACTOR_ID, ownerId)
        )).thenReturn(false, true);

        assertThat(service.getFriendCount(ACTOR_ID, ownerId)).isEmpty();
        when(friendshipRepository.countVisibleActiveFriendUserIds(
                ownerId, ACTOR_ID
        )).thenReturn(0L);
        assertThat(service.getFriendCount(ACTOR_ID, ownerId))
                .isEqualTo(OptionalLong.of(0L));
    }

    @Test
    void incompatibleExistingTransactionIsRejectedBeforeQueries() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(
                false
        );
        TransactionSynchronizationManager
                .setCurrentTransactionIsolationLevel(
                        TransactionDefinition.ISOLATION_READ_COMMITTED
                );
        try {
            assertThatThrownBy(() -> service.getOwnBlockedUsers(
                    ACTOR_ID, PAGEABLE
            )).isInstanceOf(IllegalTransactionStateException.class)
                    .hasMessageContaining("REPEATABLE_READ");
        } finally {
            TransactionSynchronizationManager.clear();
        }

        verifyNoInteractions(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                userBlockRepository
        );
    }

    private void eligibleFriendActor() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, true, "Actor")));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    private User user(UUID id, boolean verified, String displayName) {
        return new User(
                id,
                id + "@example.com",
                "hash",
                displayName,
                NOW,
                NOW,
                verified ? NOW : null
        );
    }

    private UserProfile profile(
            UUID id,
            String username,
            String avatarObjectKey
    ) {
        UserProfile profile = UserProfile.create(id, username, NOW);
        if (avatarObjectKey != null) {
            profile.updateAvatarObjectKey(avatarObjectKey, NOW);
        }
        return profile;
    }

    private void assertIneligible(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendManagementException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        FriendManagementFailureReason
                                                .ACTOR_NOT_ELIGIBLE
                                )
                );
    }

    private void assertReason(
            Runnable operation,
            FriendManagementFailureReason reason
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendManagementException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(reason)
                );
    }

    private static UUID uuid(long value) {
        return new UUID(0L, value);
    }
}
