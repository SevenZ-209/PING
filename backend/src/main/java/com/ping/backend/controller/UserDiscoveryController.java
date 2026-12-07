package com.ping.backend.controller;

import com.ping.backend.dto.SliceResponse;
import com.ping.backend.dto.social.DiscoveryUserResponse;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.service.UserDiscoveryService;
import com.ping.backend.service.model.DiscoveryResult;
import com.ping.backend.validation.PublicPaginationValidator;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.UUID;

@SocialApiController
@RequestMapping("/api/v1/users")
public class UserDiscoveryController {

    private final AuthenticatedActorResolver actorResolver;
    private final PublicPaginationValidator paginationValidator;
    private final UserDiscoveryService discoveryService;

    public UserDiscoveryController(
            AuthenticatedActorResolver actorResolver,
            PublicPaginationValidator paginationValidator,
            UserDiscoveryService discoveryService
    ) {
        this.actorResolver = actorResolver;
        this.paginationValidator = paginationValidator;
        this.discoveryService = discoveryService;
    }

    @GetMapping("/search")
    public ResponseEntity<SliceResponse<DiscoveryUserResponse>> searchUsers(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam String q,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);

        Pageable pageable = paginationValidator.create(page, size, sort);

        Slice<DiscoveryResult> results = discoveryService.searchUsers(
                actorId,
                q,
                pageable
        );

        return SocialHttpResponses.noStore(
                SliceResponse.from(results, DiscoveryUserResponse::from)
        );
    }
}