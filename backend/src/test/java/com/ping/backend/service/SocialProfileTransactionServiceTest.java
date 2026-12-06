package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SocialProfileTransactionServiceTest {

    private static final UUID ACTOR_ID = new UUID(0, 1);
    private static final Instant CREATED_AT =
            Instant.parse("2026-12-04T00:00:00Z");
    private static final Instant NOW =
            Instant.parse("2026-12-04T01:00:00.123456789Z");
    private static final Instant EXPECTED_NOW =
            Instant.parse("2026-12-04T01:00:00.123456Z");

    @Mock
    private UserRepository userRepository;
    @Mock
    private UserProfileRepository userProfileRepository;
    @Mock
    private Clock clock;

    private SocialProfileTransactionService service;

    @BeforeEach
    void setUp() {
        service = new SocialProfileTransactionService(
                userRepository,
                userProfileRepository,
                clock
        );
    }

    @Test
    void updateDisplayName_locksProfileThenUserMutatesAndFlushes() {
        User user = user(true, "Original");
        UserProfile profile = profile();
        when(userProfileRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(profile));
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user));
        when(clock.instant()).thenReturn(NOW);

        service.updateDisplayName(ACTOR_ID, "Nguyễn An");

        InOrder order = inOrder(
                userProfileRepository,
                userRepository,
                clock
        );
        order.verify(userProfileRepository).findByIdForUpdate(ACTOR_ID);
        order.verify(userRepository).findByIdForUpdate(ACTOR_ID);
        order.verify(clock).instant();
        order.verify(userRepository).flush();
        assertThat(user.getDisplayName()).isEqualTo("Nguyễn An");
        assertThat(user.getUpdatedAt()).isEqualTo(EXPECTED_NOW);
        assertThat(profile.getUpdatedAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void updateDisplayName_unchangedReturnsWithoutClockOrFlush() {
        User user = user(true, "Same Name");
        when(userProfileRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(profile()));
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user));

        service.updateDisplayName(ACTOR_ID, "Same Name");

        verifyNoInteractions(clock);
        verify(userRepository, never()).flush();
        assertThat(user.getUpdatedAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void updateDisplayName_requiresProfileAndVerifiedUser() {
        when(userProfileRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(profile()));
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(user(false, "Original")));

        assertIneligible(() ->
                service.updateDisplayName(ACTOR_ID, "Replacement")
        );
        assertIneligible(() ->
                service.updateDisplayName(ACTOR_ID, "Replacement")
        );

        verifyNoInteractions(clock);
        verify(userRepository, never()).flush();
    }

    @Test
    void updateBio_locksProfileValidatesUserMutatesAndFlushes() {
        UserProfile profile = profile();
        when(userProfileRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(profile));
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(true, "Actor")));
        when(clock.instant()).thenReturn(NOW);

        service.updateBio(ACTOR_ID, "  Cà phê?  ");

        InOrder order = inOrder(
                userProfileRepository,
                userRepository,
                clock
        );
        order.verify(userProfileRepository).findByIdForUpdate(ACTOR_ID);
        order.verify(userRepository).findById(ACTOR_ID);
        order.verify(clock).instant();
        order.verify(userProfileRepository).flush();
        assertThat(profile.getBio()).isEqualTo("  Cà phê?  ");
        assertThat(profile.getUpdatedAt()).isEqualTo(EXPECTED_NOW);
    }

    @Test
    void updateBio_unchangedAndAlreadyClearReturnWithoutClockOrFlush() {
        UserProfile profile = profile();
        profile.updateBio("Existing", CREATED_AT);
        when(userProfileRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(profile))
                .thenReturn(Optional.of(profile()));
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(true, "Actor")));

        service.updateBio(ACTOR_ID, "Existing");
        service.updateBio(ACTOR_ID, null);

        verifyNoInteractions(clock);
        verify(userProfileRepository, never()).flush();
    }

    @Test
    void updateBio_requiresProfileAndVerifiedUser() {
        when(userProfileRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(profile()));
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(false, "Actor")));

        assertIneligible(() -> service.updateBio(ACTOR_ID, "Bio"));
        assertIneligible(() -> service.updateBio(ACTOR_ID, "Bio"));

        verifyNoInteractions(clock);
        verify(userProfileRepository, never()).flush();
    }

    @Test
    void flushFailuresPropagateWithoutTranslation() {
        User displayUser = user(true, "Original");
        when(userProfileRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(profile()));
        when(userRepository.findByIdForUpdate(ACTOR_ID))
                .thenReturn(Optional.of(displayUser));
        when(clock.instant()).thenReturn(NOW);
        RuntimeException failure = new RuntimeException("flush failed");
        doThrow(failure).when(userRepository).flush();

        assertThatThrownBy(() -> service.updateDisplayName(
                ACTOR_ID,
                "Replacement"
        )).isSameAs(failure);
    }

    @Test
    void internalArgumentsAreValidatedBeforeRepositories() {
        assertThatThrownBy(() -> service.updateDisplayName(null, "Name"))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() ->
                service.updateDisplayName(ACTOR_ID, null)
        ).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.updateBio(null, null))
                .isInstanceOf(NullPointerException.class);

        verifyNoInteractions(
                userRepository,
                userProfileRepository,
                clock
        );
    }

    private User user(boolean verified, String displayName) {
        return new User(
                ACTOR_ID,
                "actor@example.com",
                "password-hash",
                displayName,
                CREATED_AT,
                CREATED_AT,
                verified ? CREATED_AT : null
        );
    }

    private UserProfile profile() {
        return UserProfile.create(ACTOR_ID, "actor.user", CREATED_AT);
    }

    private void assertIneligible(ThrowingCall operation) {
        assertThatThrownBy(operation::invoke)
                .isInstanceOfSatisfying(
                        SocialProfileException.class,
                        failure -> assertThat(failure.getReason()).isEqualTo(
                                SocialProfileFailureReason.ACTOR_NOT_ELIGIBLE
                        )
                );
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
