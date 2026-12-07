package com.ping.backend.controller;

import com.ping.backend.dto.social.OwnSocialProfileResponse;
import com.ping.backend.dto.social.UpdateBioRequest;
import com.ping.backend.dto.social.UpdateDisplayNameRequest;
import com.ping.backend.dto.social.VisibleSocialProfileResponse;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.service.SocialProfileQueryService;
import com.ping.backend.service.SocialProfileService;
import com.ping.backend.service.model.OwnSocialProfile;
import com.ping.backend.service.model.VisibleSocialProfile;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;

import java.util.UUID;

@SocialApiController
@RequestMapping("/api/v1/users")
public class SocialProfileController {

    private final AuthenticatedActorResolver actorResolver;
    private final SocialProfileQueryService queryService;
    private final SocialProfileService profileService;

    public SocialProfileController(
            AuthenticatedActorResolver actorResolver,
            SocialProfileQueryService queryService,
            SocialProfileService profileService
    ) {
        this.actorResolver = actorResolver;
        this.queryService = queryService;
        this.profileService = profileService;
    }

    @GetMapping("/me/profile")
    public ResponseEntity<OwnSocialProfileResponse> getOwnProfile(
            @AuthenticationPrincipal Jwt jwt
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        OwnSocialProfile profile = queryService.getOwnSocialProfile(actorId);
        return SocialHttpResponses.noStore(new OwnSocialProfileResponse(
                profile.userId(),
                profile.username(),
                profile.displayName(),
                profile.bio(),
                profile.friendListVisibility(),
                profile.friendCount()
        ));
    }

    @GetMapping("/{userId}/profile")
    public ResponseEntity<VisibleSocialProfileResponse> getVisibleProfile(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID userId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        VisibleSocialProfile profile = queryService.getVisibleSocialProfile(
                actorId,
                userId
        );
        Long friendCount = profile.friendCount().isPresent()
                ? profile.friendCount().getAsLong()
                : null;
        return SocialHttpResponses.noStore(new VisibleSocialProfileResponse(
                profile.userId(),
                profile.username(),
                profile.displayName(),
                profile.bio(),
                friendCount
        ));
    }

    @PatchMapping(
            path = "/me/profile/display-name",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Void> updateDisplayName(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UpdateDisplayNameRequest request
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        profileService.updateDisplayName(actorId, request.displayName());
        return SocialHttpResponses.noStoreNoContent();
    }

    @PatchMapping(
            path = "/me/profile/bio",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Void> updateBio(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UpdateBioRequest request
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        profileService.updateBio(actorId, request.bio());
        return SocialHttpResponses.noStoreNoContent();
    }
}
