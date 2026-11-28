
package com.ping.backend.service;

import com.ping.backend.dto.auth.LogoutRequest;
import com.ping.backend.security.RefreshTokenGenerator;
import com.ping.backend.validation.RefreshTokenValidator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LogoutService {

    private final RefreshTokenValidator refreshTokenValidator;
    private final RefreshTokenGenerator refreshTokenGenerator;
    private final LogoutTransactionService transactionService;

    public LogoutService(
            RefreshTokenValidator refreshTokenValidator,
            RefreshTokenGenerator refreshTokenGenerator,
            LogoutTransactionService transactionService
    ) {
        this.refreshTokenValidator = refreshTokenValidator;
        this.refreshTokenGenerator = refreshTokenGenerator;
        this.transactionService = transactionService;
    }

    @Transactional(propagation = Propagation.NEVER)
    public void logout(LogoutRequest request) {
        String validatedToken =
                refreshTokenValidator.validate(request.refreshToken());

        String tokenHash =
                refreshTokenGenerator.hash(validatedToken);

        transactionService.logout(tokenHash);
    }
}
