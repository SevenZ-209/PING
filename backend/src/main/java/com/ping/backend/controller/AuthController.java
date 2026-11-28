package com.ping.backend.controller;

import com.ping.backend.dto.auth.RegisterRequest;
import com.ping.backend.dto.auth.RefreshRequest;
import com.ping.backend.dto.auth.RefreshResponse;
import com.ping.backend.service.RefreshService;
import com.ping.backend.service.AuthService;
import com.ping.backend.dto.auth.LogoutRequest;
import com.ping.backend.service.LogoutService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.ping.backend.dto.VerifyEmailRequest;
import jakarta.validation.Valid;

import java.util.Map;

import com.ping.backend.service.EmailVerificationService;
import com.ping.backend.dto.auth.ResendVerificationRequest;
import com.ping.backend.dto.auth.LoginRequest;
import com.ping.backend.dto.auth.LoginResponse;
import com.ping.backend.service.LoginService;
import org.springframework.http.CacheControl;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    private final LogoutService logoutService;

    private final EmailVerificationService emailVerificationService;

    private final RefreshService refreshService;

    private final LoginService loginService;

    public AuthController(
            AuthService authService,
            EmailVerificationService emailVerificationService,
            LoginService loginService,
            RefreshService refreshService,
            LogoutService logoutService
    ) {
        this.authService = authService;
        this.emailVerificationService = emailVerificationService;
        this.loginService = loginService;
        this.refreshService = refreshService;
        this.logoutService = logoutService;
    }

    @PostMapping("/register")
    public ResponseEntity<Map<String, String>> register(
            @RequestBody RegisterRequest request
    ) {
        authService.register(request);

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(Map.of(
                        "message", "Registration successful"
                ));
    }


    @PostMapping("/verify-email")
    public ResponseEntity<Map<String, String>> verifyEmail(
            @Valid @RequestBody VerifyEmailRequest request
    ) {
        emailVerificationService.verifyToken(request.token());

        return ResponseEntity.ok(
                Map.of("message", "Email verified successfully")
        );
    }


    @PostMapping("/resend-verification")
    public ResponseEntity<Map<String, String>> resendVerification(
            @RequestBody ResendVerificationRequest request
    ) {
        emailVerificationService.resendVerification(request);

        return ResponseEntity.ok(
                Map.of(
                        "message",
                        "If eligible, a verification email will be sent"
                )
        );
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @RequestBody LoginRequest request
    ) {
        LoginResponse response = loginService.login(request);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .body(response);
    }

    @PostMapping("/refresh")
    public ResponseEntity<RefreshResponse> refresh(
            @RequestBody RefreshRequest request
    ) {
        RefreshResponse response = refreshService.refresh(request);

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("Pragma", "no-cache")
                .body(response);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            @RequestBody LogoutRequest request
    ) {
        logoutService.logout(request);

        return ResponseEntity.noContent().build();
    }


}