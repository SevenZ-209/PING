package com.ping.backend.service;

import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PingActorAuthorizationServiceTest {

    private static final UUID ACTOR_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000010"
    );

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    private PingActorAuthorizationService service;

    @BeforeEach
    void setUp() {
        service = new PingActorAuthorizationService(
                userRepository,
                userProfileRepository
        );
    }

    @Test
    void requireExistingActor_distinguishesMissingFromExistingUnverified() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false, true);

        assertThatThrownBy(() -> service.requireExistingActor(ACTOR_ID))
                .isInstanceOf(CurrentUserNotFoundException.class);

        assertThatCode(() -> service.requireExistingActor(ACTOR_ID))
                .doesNotThrowAnyException();

        verify(userProfileRepository, never()).existsById(ACTOR_ID);
        verify(userRepository, never()).findById(ACTOR_ID);
    }

    @Test
    void requireSociallyEligibleActor_separatesMissingUnverifiedAndProfileless() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false, true, true, true);
        when(userRepository.existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID))
                .thenReturn(false, true, true);
        when(userProfileRepository.existsById(ACTOR_ID))
                .thenReturn(false, true);

        assertThatThrownBy(() -> service.requireSociallyEligibleActor(ACTOR_ID))
                .isInstanceOf(CurrentUserNotFoundException.class);

        assertThatThrownBy(() -> service.requireSociallyEligibleActor(ACTOR_ID))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason())
                                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE)
                );

        assertThatThrownBy(() -> service.requireSociallyEligibleActor(ACTOR_ID))
                .isInstanceOfSatisfying(
                        PingException.class,
                        ex -> assertThat(ex.getReason())
                                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE)
                );

        assertThatCode(() -> service.requireSociallyEligibleActor(ACTOR_ID))
                .doesNotThrowAnyException();

        verify(userRepository, times(4)).existsById(ACTOR_ID);
        verify(userRepository, never()).findById(ACTOR_ID);
        verify(userProfileRepository, never()).findById(ACTOR_ID);
    }

    @Test
    void hostAndActorEligibility_reEvaluatesFreshlyWithoutCaching() {
        when(userRepository.existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID))
                .thenReturn(true, false);
        when(userProfileRepository.existsById(ACTOR_ID))
                .thenReturn(true);

        assertThat(service.isSociallyEligible(ACTOR_ID)).isTrue();
        assertThat(service.isHostSociallyEligible(ACTOR_ID)).isFalse();
        verify(userRepository, times(2)).existsByIdAndEmailVerifiedAtIsNotNull(ACTOR_ID);
    }

    @Test
    void nullIds_areRejectedImmediately() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.requireExistingActor(null));
        assertThatNullPointerException()
                .isThrownBy(() -> service.requireSociallyEligibleActor(null));
        assertThatNullPointerException()
                .isThrownBy(() -> service.isSociallyEligible(null));
        assertThatNullPointerException()
                .isThrownBy(() -> service.isHostSociallyEligible(null));
    }
}
