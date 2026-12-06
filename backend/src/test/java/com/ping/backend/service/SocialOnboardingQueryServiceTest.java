package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SocialOnboardingQueryServiceTest {

    private static final UUID ACTOR_ID = UUID.randomUUID();

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    private SocialOnboardingQueryService service;

    @BeforeEach
    void setUp() {
        service = new SocialOnboardingQueryService(
                userRepository,
                userProfileRepository
        );
    }

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void isOnboardingCompleted_missingAccount_rejects() {
        when(userRepository.findById(ACTOR_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.isOnboardingCompleted(ACTOR_ID))
                .isInstanceOfSatisfying(
                        SocialOnboardingException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        SocialOnboardingFailureReason
                                                .ACTOR_NOT_ELIGIBLE
                                )
                );

        verifyNoInteractions(userProfileRepository);
    }

    @Test
    void isOnboardingCompleted_unverifiedAccount_returnsFalse() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(false)));

        assertThat(service.isOnboardingCompleted(ACTOR_ID)).isFalse();

        verifyNoInteractions(userProfileRepository);
    }

    @Test
    void isOnboardingCompleted_verifiedWithoutProfile_returnsFalse() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(false);

        assertThat(service.isOnboardingCompleted(ACTOR_ID)).isFalse();
    }

    @Test
    void isOnboardingCompleted_verifiedWithProfile_returnsTrue() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(true);

        assertThat(service.isOnboardingCompleted(ACTOR_ID)).isTrue();
    }

    @Test
    void isOnboardingCompleted_incompatibleTransaction_rejectsBeforeQueries() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        assertThatThrownBy(() -> service.isOnboardingCompleted(ACTOR_ID))
                .isInstanceOf(IllegalTransactionStateException.class);

        verifyNoInteractions(userRepository, userProfileRepository);
    }

    private User user(boolean verified) {
        Instant now = Instant.parse("2026-12-03T00:00:00Z");
        return new User(
                ACTOR_ID,
                "actor@example.com",
                "password-hash",
                "Actor",
                now,
                now,
                verified ? now : null
        );
    }
}
