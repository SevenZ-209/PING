package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SocialOnboardingTransactionServiceTest {

    private static final UUID ACTOR_ID = UUID.randomUUID();

    private static final Instant NOW = Instant.parse(
            "2026-12-03T10:15:30.123456789Z"
    );

    private static final Instant EXPECTED_NOW = Instant.parse(
            "2026-12-03T10:15:30.123456Z"
    );

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    @Mock
    private Clock clock;

    private SocialOnboardingTransactionService service;

    @BeforeEach
    void setUp() {
        service = new SocialOnboardingTransactionService(
                userRepository,
                userProfileRepository,
                clock
        );
    }

    @Test
    void completeOnboarding_validClaim_locksCreatesPersistsAndFlushes() {
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.empty());
        when(clock.instant()).thenReturn(NOW);
        ArgumentCaptor<UserProfile> profileCaptor =
                ArgumentCaptor.forClass(UserProfile.class);

        service.completeOnboarding(ACTOR_ID, "ping.user");

        InOrder order = inOrder(
                userRepository,
                userProfileRepository,
                clock
        );
        order.verify(userRepository).findByIdForUpdate(ACTOR_ID);
        order.verify(userProfileRepository).findById(ACTOR_ID);
        order.verify(clock).instant();
        order.verify(userProfileRepository)
                .persist(profileCaptor.capture());
        order.verify(userProfileRepository).flush();

        UserProfile profile = profileCaptor.getValue();
        assertThat(profile.getUserId()).isEqualTo(ACTOR_ID);
        assertThat(profile.getUsername()).isEqualTo("ping.user");
        assertThat(profile.getBio()).isNull();
        assertThat(profile.getAvatarObjectKey()).isNull();
        assertThat(profile.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.PRIVATE);
        assertThat(profile.getCreatedAt()).isEqualTo(EXPECTED_NOW);
        assertThat(profile.getUpdatedAt()).isEqualTo(EXPECTED_NOW);
    }

    @Test
    void completeOnboarding_missingActor_rejectsAfterLockLookup() {
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.completeOnboarding(ACTOR_ID, "ping.user"),
                SocialOnboardingFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verifyNoInteractions(userProfileRepository, clock);
    }

    @Test
    void completeOnboarding_unverifiedActor_rejectsBeforeProfileLookup() {
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(false)));

        assertReason(
                () -> service.completeOnboarding(ACTOR_ID, "ping.user"),
                SocialOnboardingFailureReason.ACTOR_NOT_ELIGIBLE
        );

        verifyNoInteractions(userProfileRepository, clock);
    }

    @Test
    void completeOnboarding_sameUsername_returnsWithoutMutation() {
        UserProfile existing = UserProfile.create(
                ACTOR_ID,
                "ping.user",
                EXPECTED_NOW.minusSeconds(10)
        );
        existing.updateBio("Existing bio", EXPECTED_NOW.minusSeconds(5));
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(existing));

        service.completeOnboarding(ACTOR_ID, "ping.user");

        assertThat(existing.getBio()).isEqualTo("Existing bio");
        assertThat(existing.getUpdatedAt())
                .isEqualTo(EXPECTED_NOW.minusSeconds(5));
        verifyNoInteractions(clock);
        verify(userProfileRepository, never()).persist(any());
        verify(userProfileRepository, never()).flush();
    }

    @Test
    void completeOnboarding_existingReservedUsernameRetry_succeeds() {
        UserProfile existing = UserProfile.create(
                ACTOR_ID,
                "admin",
                EXPECTED_NOW
        );
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(existing));

        service.completeOnboarding(ACTOR_ID, "admin");

        verifyNoInteractions(clock);
        verify(userProfileRepository, never()).persist(any());
        verify(userProfileRepository, never()).flush();
    }

    @Test
    void completeOnboarding_differentUsername_rejectsWithoutMutation() {
        UserProfile existing = UserProfile.create(
                ACTOR_ID,
                "first.user",
                EXPECTED_NOW
        );
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(existing));

        assertReason(
                () -> service.completeOnboarding(ACTOR_ID, "second.user"),
                SocialOnboardingFailureReason.ALREADY_ONBOARDED
        );

        verifyNoInteractions(clock);
        verify(userProfileRepository, never()).persist(any());
        verify(userProfileRepository, never()).flush();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ping",
            "admin",
            "administrator",
            "support",
            "official",
            "system",
            "moderator",
            "root",
            "security",
            "help"
    })
    void completeOnboarding_reservedUsername_rejectsNewClaim(String username) {
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.empty());

        assertReason(
                () -> service.completeOnboarding(ACTOR_ID, username),
                SocialOnboardingFailureReason.USERNAME_RESERVED
        );

        verifyNoInteractions(clock);
        verify(userProfileRepository, never()).persist(any());
        verify(userProfileRepository, never()).flush();
    }

    @Test
    void completeOnboarding_usernameContainingReservedWord_isAllowed() {
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.empty());
        when(clock.instant()).thenReturn(NOW);

        service.completeOnboarding(ACTOR_ID, "admin.user");

        verify(userProfileRepository).persist(any(UserProfile.class));
        verify(userProfileRepository).flush();
    }

    @Test
    void completeOnboarding_flushFailure_propagates() {
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.findById(ACTOR_ID))
                .thenReturn(Optional.empty());
        when(clock.instant()).thenReturn(NOW);
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("failure");
        doThrow(failure).when(userProfileRepository).flush();

        assertThatThrownBy(() ->
                service.completeOnboarding(ACTOR_ID, "ping.user")
        ).isSameAs(failure);
    }

    @Test
    void completeOnboarding_nullInternalArguments_reject() {
        assertThatThrownBy(() ->
                service.completeOnboarding(null, "ping.user")
        ).isInstanceOf(NullPointerException.class)
                .hasMessage("actorId is required");
        assertThatThrownBy(() ->
                service.completeOnboarding(ACTOR_ID, null)
        ).isInstanceOf(NullPointerException.class)
                .hasMessage("canonicalUsername is required");

        verifyNoInteractions(userRepository, userProfileRepository, clock);
    }

    private User user(boolean verified) {
        Instant createdAt = EXPECTED_NOW.minusSeconds(60);
        return new User(
                ACTOR_ID,
                "actor@example.com",
                "password-hash",
                "Actor",
                createdAt,
                createdAt,
                verified ? createdAt : null
        );
    }

    private void assertReason(
            ThrowingCall call,
            SocialOnboardingFailureReason reason
    ) {
        assertThatThrownBy(call::invoke)
                .isInstanceOfSatisfying(
                        SocialOnboardingException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(reason)
                );
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
