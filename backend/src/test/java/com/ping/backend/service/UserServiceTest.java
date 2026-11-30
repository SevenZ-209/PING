package com.ping.backend.service;

import com.ping.backend.dto.user.CurrentUserResponse;
import com.ping.backend.entity.User;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private UserService userService;

    private final UUID userId = UUID.randomUUID();
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private void assertMapping(Instant verifiedAt, boolean expected) {
        User user = new User(userId, "user@example.com", "test-hash",
                "PING User", now, now, verifiedAt);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        assertThat(userService.getCurrentUser(userId)).isEqualTo(
                new CurrentUserResponse(userId, "user@example.com", "PING User", expected));
        verify(userRepository).findById(userId);
        verifyNoMoreInteractions(userRepository);
    }

    @Test
    void getCurrentUser_verifiedUser_mapsResponse() {
        assertMapping(now, true);
    }

    @Test
    void getCurrentUser_unverifiedUser_mapsResponse() {
        assertMapping(null, false);
    }

    @Test
    void getCurrentUser_missingUser_throwsCurrentUserNotFound() {
        when(userRepository.findById(userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> userService.getCurrentUser(userId))
                .isInstanceOf(CurrentUserNotFoundException.class);
        verify(userRepository).findById(userId);
        verifyNoMoreInteractions(userRepository);
    }

    @Test
    void getCurrentUser_repositoryFailure_propagatesOriginalException() {
        var failure = new DataAccessResourceFailureException("Database unavailable");
        when(userRepository.findById(userId)).thenThrow(failure);

        assertThatThrownBy(() -> userService.getCurrentUser(userId)).isSameAs(failure);
        verify(userRepository).findById(userId);
        verifyNoMoreInteractions(userRepository);
    }
}
