package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserPair;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.OwnSocialProfile;
import com.ping.backend.service.model.VisibleSocialProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SocialProfileQueryServiceTest {

    private static final UUID VIEWER_ID = new UUID(0, 1);
    private static final UUID TARGET_ID = new UUID(0, 2);
    private static final Instant NOW = Instant.parse("2026-12-04T00:00:00Z");

    @Mock
    private UserRepository userRepository;
    @Mock
    private UserProfileRepository userProfileRepository;
    @Mock
    private FriendshipRepository friendshipRepository;
    @Mock
    private UserBlockRepository userBlockRepository;

    private SocialProfileQueryService service;

    @BeforeEach
    void setUp() {
        service = new SocialProfileQueryService(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                userBlockRepository
        );
    }

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void getOwnSocialProfile_returnsOwnFieldsVisibilityAndRawCount() {
        User actor = user(VIEWER_ID, true, "Nguyễn An");
        UserProfile profile = profile(VIEWER_ID, "nguyen.an");
        profile.updateBio("Coffee", NOW.plusSeconds(1));
        profile.updateAvatarObjectKey("avatars/actor", NOW.plusSeconds(2));
        profile.updateFriendListVisibility(
                FriendListVisibility.PUBLIC,
                NOW.plusSeconds(3)
        );
        when(userRepository.findById(VIEWER_ID))
                .thenReturn(Optional.of(actor));
        when(userProfileRepository.findById(VIEWER_ID))
                .thenReturn(Optional.of(profile));
        when(friendshipRepository.countActiveForUser(VIEWER_ID))
                .thenReturn(7L);

        OwnSocialProfile result = service.getOwnSocialProfile(VIEWER_ID);

        assertThat(result).isEqualTo(new OwnSocialProfile(
                VIEWER_ID,
                "nguyen.an",
                "Nguyễn An",
                "Coffee",
                "avatars/actor",
                FriendListVisibility.PUBLIC,
                7L
        ));
    }

    @Test
    void getOwnSocialProfile_rejectsMissingUnverifiedAndNonOnboardedActor() {
        when(userRepository.findById(VIEWER_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(user(VIEWER_ID, false, "Viewer")))
                .thenReturn(Optional.of(user(VIEWER_ID, true, "Viewer")));
        when(userProfileRepository.findById(VIEWER_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.getOwnSocialProfile(VIEWER_ID),
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertReason(
                () -> service.getOwnSocialProfile(VIEWER_ID),
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );
        assertReason(
                () -> service.getOwnSocialProfile(VIEWER_ID),
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verifyNoInteractions(friendshipRepository, userBlockRepository);
    }

    @Test
    void getVisibleSocialProfile_strangerReceivesBasicFieldsAndHiddenCount() {
        stubAccount(VIEWER_ID, "viewer", "Viewer");
        UserProfile target = profile(TARGET_ID, "target");
        target.updateFriendListVisibility(
                FriendListVisibility.PRIVATE,
                NOW.plusSeconds(1)
        );
        when(userRepository.findById(TARGET_ID))
                .thenReturn(Optional.of(user(TARGET_ID, true, "Target")));
        when(userProfileRepository.findById(TARGET_ID))
                .thenReturn(Optional.of(target));
        when(userBlockRepository.existsEitherDirection(VIEWER_ID, TARGET_ID))
                .thenReturn(false);
        when(friendshipRepository.existsActiveByPair(
                UserPair.of(VIEWER_ID, TARGET_ID)
        )).thenReturn(false);

        VisibleSocialProfile result = service.getVisibleSocialProfile(
                VIEWER_ID,
                TARGET_ID
        );

        assertThat(result.userId()).isEqualTo(TARGET_ID);
        assertThat(result.username()).isEqualTo("target");
        assertThat(result.displayName()).isEqualTo("Target");
        assertThat(result.friendCount()).isEmpty();
        verify(friendshipRepository, never())
                .countVisibleActiveFriendUserIds(TARGET_ID, VIEWER_ID);
    }

    @Test
    void getVisibleSocialProfile_activeFriendReceivesFilteredCount() {
        stubAccount(VIEWER_ID, "viewer", "Viewer");
        stubAccount(TARGET_ID, "target", "Target");
        when(userBlockRepository.existsEitherDirection(VIEWER_ID, TARGET_ID))
                .thenReturn(false);
        when(friendshipRepository.existsActiveByPair(
                UserPair.of(VIEWER_ID, TARGET_ID)
        )).thenReturn(true);
        when(friendshipRepository.countVisibleActiveFriendUserIds(
                TARGET_ID,
                VIEWER_ID
        )).thenReturn(4L);

        VisibleSocialProfile result = service.getVisibleSocialProfile(
                VIEWER_ID,
                TARGET_ID
        );

        assertThat(result.friendCount()).isEqualTo(OptionalLong.of(4));
    }

    @Test
    void getVisibleSocialProfile_selfReturnsRawCountWithoutOwnOnlyFields() {
        stubAccount(VIEWER_ID, "viewer", "Viewer");
        when(friendshipRepository.countActiveForUser(VIEWER_ID))
                .thenReturn(5L);

        VisibleSocialProfile result = service.getVisibleSocialProfile(
                VIEWER_ID,
                VIEWER_ID
        );

        assertThat(result).isEqualTo(new VisibleSocialProfile(
                VIEWER_ID,
                "viewer",
                "Viewer",
                null,
                null,
                OptionalLong.of(5)
        ));
        verifyNoInteractions(userBlockRepository);
    }

    @Test
    void getVisibleSocialProfile_bilateralBlockUsesUniformFailure() {
        stubAccount(VIEWER_ID, "viewer", "Viewer");
        stubAccount(TARGET_ID, "target", "Target");
        when(userBlockRepository.existsEitherDirection(VIEWER_ID, TARGET_ID))
                .thenReturn(true);

        assertReason(
                () -> service.getVisibleSocialProfile(VIEWER_ID, TARGET_ID),
                SocialProfileFailureReason.PROFILE_NOT_ACCESSIBLE
        );

        verifyNoInteractions(friendshipRepository);
    }

    @Test
    void getVisibleSocialProfile_targetStatesUseUniformFailure() {
        stubAccount(VIEWER_ID, "viewer", "Viewer");
        when(userRepository.findById(TARGET_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(user(TARGET_ID, false, "Target")))
                .thenReturn(Optional.of(user(TARGET_ID, true, "Target")));
        when(userProfileRepository.findById(TARGET_ID))
                .thenReturn(Optional.empty());

        for (int attempt = 0; attempt < 3; attempt++) {
            assertReason(
                    () -> service.getVisibleSocialProfile(
                            VIEWER_ID,
                            TARGET_ID
                    ),
                    SocialProfileFailureReason.PROFILE_NOT_ACCESSIBLE
            );
        }
    }

    @Test
    void getVisibleSocialProfile_ineligibleViewerFailsBeforeTargetReads() {
        when(userRepository.findById(VIEWER_ID))
                .thenReturn(Optional.of(user(VIEWER_ID, false, "Viewer")));

        assertReason(
                () -> service.getVisibleSocialProfile(VIEWER_ID, TARGET_ID),
                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verify(userRepository, never()).findById(TARGET_ID);
        verifyNoInteractions(friendshipRepository, userBlockRepository);
    }

    @Test
    void queries_rejectIncompatibleCallerTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        assertThatThrownBy(() -> service.getOwnSocialProfile(VIEWER_ID))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> service.getVisibleSocialProfile(
                VIEWER_ID,
                TARGET_ID
        )).isInstanceOf(IllegalTransactionStateException.class);

        verifyNoInteractions(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                userBlockRepository
        );
    }

    @Test
    void queries_requireIdentifiers() {
        assertThatThrownBy(() -> service.getOwnSocialProfile(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.getVisibleSocialProfile(
                null,
                TARGET_ID
        )).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.getVisibleSocialProfile(
                VIEWER_ID,
                null
        )).isInstanceOf(NullPointerException.class);
    }

    private void stubAccount(UUID id, String username, String displayName) {
        when(userRepository.findById(id))
                .thenReturn(Optional.of(user(id, true, displayName)));
        when(userProfileRepository.findById(id))
                .thenReturn(Optional.of(profile(id, username)));
    }

    private User user(UUID id, boolean verified, String displayName) {
        return new User(
                id,
                id + "@example.com",
                "password-hash",
                displayName,
                NOW,
                NOW,
                verified ? NOW : null
        );
    }

    private UserProfile profile(UUID id, String username) {
        return UserProfile.create(id, username, NOW);
    }

    private void assertReason(
            ThrowingCall operation,
            SocialProfileFailureReason reason
    ) {
        assertThatThrownBy(operation::invoke)
                .isInstanceOfSatisfying(
                        SocialProfileException.class,
                        failure -> assertThat(failure.getReason())
                                .isEqualTo(reason)
                );
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
