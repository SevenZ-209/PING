package com.ping.backend.controller;

import com.ping.backend.dto.social.CompleteOnboardingRequest;
import com.ping.backend.dto.social.OnboardingStatusResponse;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.service.SocialOnboardingQueryService;
import com.ping.backend.service.SocialOnboardingService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.UUID;

@SocialApiController
@RequestMapping("/api/v1/users/me/onboarding")
public class SocialOnboardingController {

    private final AuthenticatedActorResolver actorResolver;
    private final SocialOnboardingQueryService queryService;
    private final SocialOnboardingService onboardingService;

    public SocialOnboardingController(
            AuthenticatedActorResolver actorResolver,
            SocialOnboardingQueryService queryService,
            SocialOnboardingService onboardingService
    ) {
        this.actorResolver = actorResolver;
        this.queryService = queryService;
        this.onboardingService = onboardingService;
    }

    @GetMapping
    public ResponseEntity<OnboardingStatusResponse> getStatus(
            @AuthenticationPrincipal Jwt jwt
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        boolean completed = queryService.isOnboardingCompleted(actorId);
        return SocialHttpResponses.noStore(
                new OnboardingStatusResponse(completed)
        );
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> complete(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CompleteOnboardingRequest request
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        onboardingService.completeOnboarding(actorId, request.username());
        return SocialHttpResponses.noStoreNoContent();
    }
}
