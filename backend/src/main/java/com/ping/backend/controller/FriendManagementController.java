package com.ping.backend.controller;

import com.ping.backend.dto.SliceResponse;
import com.ping.backend.dto.social.BlockedUserResponse;
import com.ping.backend.dto.social.FriendSummaryResponse;
import com.ping.backend.dto.social.UpdateFriendListVisibilityRequest;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.service.FriendManagementQueryService;
import com.ping.backend.service.FriendManagementService;
import com.ping.backend.service.model.BlockedUserSummary;
import com.ping.backend.service.model.FriendSummary;
import com.ping.backend.validation.PublicPaginationValidator;
import jakarta.validation.Valid;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.UUID;

@SocialApiController
@RequestMapping("/api/v1/users")
public class FriendManagementController {

    private final AuthenticatedActorResolver actorResolver;
    private final PublicPaginationValidator paginationValidator;
    private final FriendManagementQueryService queryService;
    private final FriendManagementService managementService;

    public FriendManagementController(
            AuthenticatedActorResolver actorResolver,
            PublicPaginationValidator paginationValidator,
            FriendManagementQueryService queryService,
            FriendManagementService managementService
    ) {
        this.actorResolver = actorResolver;
        this.paginationValidator = paginationValidator;
        this.queryService = queryService;
        this.managementService = managementService;
    }

    @GetMapping("/me/friends")
    public ResponseEntity<SliceResponse<FriendSummaryResponse>> getOwnFriends(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        Pageable pageable = paginationValidator.create(page, size, sort);
        Slice<FriendSummary> friends = queryService.getOwnFriends(
                actorId,
                pageable
        );
        return SocialHttpResponses.noStore(
                SliceResponse.from(friends, FriendSummaryResponse::from)
        );
    }

    @GetMapping("/{userId}/friends")
    public ResponseEntity<SliceResponse<FriendSummaryResponse>> getFriendList(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID userId,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        Pageable pageable = paginationValidator.create(page, size, sort);
        Slice<FriendSummary> friends = queryService.getFriendList(
                actorId,
                userId,
                pageable
        );
        return SocialHttpResponses.noStore(
                SliceResponse.from(friends, FriendSummaryResponse::from)
        );
    }

    @DeleteMapping("/me/friends/{userId}")
    public ResponseEntity<Void> unfriend(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID userId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        managementService.unfriend(actorId, userId);
        return SocialHttpResponses.noStoreNoContent();
    }

    @GetMapping("/me/blocked-users")
    public ResponseEntity<SliceResponse<BlockedUserResponse>>
            getOwnBlockedUsers(
                    @AuthenticationPrincipal Jwt jwt,
                    @RequestParam(required = false) Integer page,
                    @RequestParam(required = false) Integer size,
                    @RequestParam(required = false) String sort
            ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        Pageable pageable = paginationValidator.create(page, size, sort);
        Slice<BlockedUserSummary> blocked = queryService.getOwnBlockedUsers(
                actorId,
                pageable
        );
        return SocialHttpResponses.noStore(
                SliceResponse.from(blocked, BlockedUserResponse::from)
        );
    }

    @PutMapping("/me/blocked-users/{userId}")
    public ResponseEntity<Void> block(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID userId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        managementService.block(actorId, userId);
        return SocialHttpResponses.noStoreNoContent();
    }

    @DeleteMapping("/me/blocked-users/{userId}")
    public ResponseEntity<Void> unblock(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID userId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        managementService.unblock(actorId, userId);
        return SocialHttpResponses.noStoreNoContent();
    }

    @PatchMapping(
            path = "/me/friend-list-visibility",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Void> updateFriendListVisibility(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UpdateFriendListVisibilityRequest request
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        managementService.updateFriendListVisibility(
                actorId,
                request.visibility()
        );
        return SocialHttpResponses.noStoreNoContent();
    }
}
