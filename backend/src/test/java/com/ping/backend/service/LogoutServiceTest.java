
package com.ping.backend.service;

import com.ping.backend.dto.auth.LogoutRequest;
import com.ping.backend.exception.InvalidRefreshRequestException;
import com.ping.backend.security.RefreshTokenGenerator;
import com.ping.backend.validation.RefreshTokenValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LogoutServiceTest {

    private static final String RAW_TOKEN =
            "A".repeat(43);

    private static final String TOKEN_HASH =
            "a".repeat(64);

    @Mock
    private RefreshTokenValidator refreshTokenValidator;

    @Mock
    private RefreshTokenGenerator refreshTokenGenerator;

    @Mock
    private LogoutTransactionService transactionService;

    @InjectMocks
    private LogoutService logoutService;

    @Test
    void logout_withValidToken_validatesHashesAndDelegatesInOrder() {
        LogoutRequest request = new LogoutRequest(RAW_TOKEN);

        when(refreshTokenValidator.validate(RAW_TOKEN))
                .thenReturn(RAW_TOKEN);

        when(refreshTokenGenerator.hash(RAW_TOKEN))
                .thenReturn(TOKEN_HASH);

        logoutService.logout(request);

        InOrder inOrder = inOrder(
                refreshTokenValidator,
                refreshTokenGenerator,
                transactionService
        );

        inOrder.verify(refreshTokenValidator)
                .validate(RAW_TOKEN);

        inOrder.verify(refreshTokenGenerator)
                .hash(RAW_TOKEN);

        inOrder.verify(transactionService)
                .logout(TOKEN_HASH);

        verifyNoMoreInteractions(
                refreshTokenValidator,
                refreshTokenGenerator,
                transactionService
        );
    }

    @Test
    void logout_withInvalidToken_doesNotHashOrDelegate() {
        String invalidToken = "invalid-token";

        LogoutRequest request =
                new LogoutRequest(invalidToken);

        InvalidRefreshRequestException failure =
                new InvalidRefreshRequestException();

        when(refreshTokenValidator.validate(invalidToken))
                .thenThrow(failure);

        assertThatThrownBy(() -> logoutService.logout(request))
                .isSameAs(failure);

        verify(refreshTokenValidator).validate(invalidToken);

        verifyNoInteractions(
                refreshTokenGenerator,
                transactionService
        );

        verifyNoMoreInteractions(refreshTokenValidator);
    }

    @Test
    void logout_whenHashingFails_propagatesExceptionWithoutDelegation() {
        LogoutRequest request = new LogoutRequest(RAW_TOKEN);

        IllegalStateException failure =
                new IllegalStateException("Hashing failed");

        when(refreshTokenValidator.validate(RAW_TOKEN))
                .thenReturn(RAW_TOKEN);

        when(refreshTokenGenerator.hash(RAW_TOKEN))
                .thenThrow(failure);

        assertThatThrownBy(() -> logoutService.logout(request))
                .isSameAs(failure);

        InOrder inOrder = inOrder(
                refreshTokenValidator,
                refreshTokenGenerator
        );

        inOrder.verify(refreshTokenValidator)
                .validate(RAW_TOKEN);

        inOrder.verify(refreshTokenGenerator)
                .hash(RAW_TOKEN);

        verifyNoInteractions(transactionService);

        verifyNoMoreInteractions(
                refreshTokenValidator,
                refreshTokenGenerator
        );
    }

    @Test
    void logout_whenTransactionServiceFails_propagatesException() {
        LogoutRequest request = new LogoutRequest(RAW_TOKEN);

        IllegalStateException failure =
                new IllegalStateException("Logout transaction failed");

        when(refreshTokenValidator.validate(RAW_TOKEN))
                .thenReturn(RAW_TOKEN);

        when(refreshTokenGenerator.hash(RAW_TOKEN))
                .thenReturn(TOKEN_HASH);

        doThrow(failure)
                .when(transactionService)
                .logout(TOKEN_HASH);

        assertThatThrownBy(() -> logoutService.logout(request))
                .isSameAs(failure);

        InOrder inOrder = inOrder(
                refreshTokenValidator,
                refreshTokenGenerator,
                transactionService
        );

        inOrder.verify(refreshTokenValidator)
                .validate(RAW_TOKEN);

        inOrder.verify(refreshTokenGenerator)
                .hash(RAW_TOKEN);

        inOrder.verify(transactionService)
                .logout(TOKEN_HASH);

        verifyNoMoreInteractions(
                refreshTokenValidator,
                refreshTokenGenerator,
                transactionService
        );
    }
}
