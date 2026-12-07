package com.ping.backend.controller;

import com.ping.backend.dto.SliceResponse;
import com.ping.backend.dto.social.FriendRequestSummaryResponse;
import com.ping.backend.dto.social.SendFriendRequestRequest;
import com.ping.backend.dto.social.SendFriendRequestResponse;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.service.FriendRequestQueryService;
import com.ping.backend.service.FriendRequestService;
import com.ping.backend.service.model.FriendRequestSummary;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.UUID;
import java.util.function.BiFunction;

@SocialApiController
@RequestMapping("/api/v1/friend-requests")
public class FriendRequestController {

    private final AuthenticatedActorResolver actorResolver;
    private final PublicPaginationValidator paginationValidator;
    private final FriendRequestService friendRequestService;
    private final FriendRequestQueryService friendRequestQueryService;

    public FriendRequestController(
            AuthenticatedActorResolver actorResolver,
            PublicPaginationValidator paginationValidator,
            FriendRequestService friendRequestService,
            FriendRequestQueryService friendRequestQueryService
    ) {
        this.actorResolver = actorResolver;
        this.paginationValidator = paginationValidator;
        this.friendRequestService = friendRequestService;
        this.friendRequestQueryService = friendRequestQueryService;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SendFriendRequestResponse> send(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody SendFriendRequestRequest request
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        UUID requestId = friendRequestService.send(
                actorId,
                request.recipientId()
        );
        return SocialHttpResponses.noStoreCreated(
                new SendFriendRequestResponse(requestId)
        );
    }

    @GetMapping("/incoming")
    public ResponseEntity<SliceResponse<FriendRequestSummaryResponse>>
            getIncoming(
                    @AuthenticationPrincipal Jwt jwt,
                    @RequestParam(required = false) Integer page,
                    @RequestParam(required = false) Integer size,
                    @RequestParam(required = false) String sort
            ) {
        return listRequests(
                jwt,
                page,
                size,
                sort,
                friendRequestQueryService::getIncomingRequests
        );
    }

    @GetMapping("/outgoing")
    public ResponseEntity<SliceResponse<FriendRequestSummaryResponse>>
            getOutgoing(
                    @AuthenticationPrincipal Jwt jwt,
                    @RequestParam(required = false) Integer page,
                    @RequestParam(required = false) Integer size,
                    @RequestParam(required = false) String sort
            ) {
        return listRequests(
                jwt,
                page,
                size,
                sort,
                friendRequestQueryService::getOutgoingRequests
        );
    }

    @PostMapping("/{requestId}/accept")
    public ResponseEntity<Void> accept(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        friendRequestService.accept(actorId, requestId);
        return SocialHttpResponses.noStoreNoContent();
    }

    @PostMapping("/{requestId}/decline")
    public ResponseEntity<Void> decline(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        friendRequestService.decline(actorId, requestId);
        return SocialHttpResponses.noStoreNoContent();
    }

    @DeleteMapping("/{requestId}")
    public ResponseEntity<Void> cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID requestId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        friendRequestService.cancel(actorId, requestId);
        return SocialHttpResponses.noStoreNoContent();
    }

    private ResponseEntity<SliceResponse<FriendRequestSummaryResponse>>
            listRequests(
                    Jwt jwt,
                    Integer page,
                    Integer size,
                    String sort,
                    BiFunction<
                            UUID,
                            Pageable,
                            Slice<FriendRequestSummary>
                    > query
            ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        Pageable pageable = paginationValidator.create(page, size, sort);
        Slice<FriendRequestSummary> requests = query.apply(actorId, pageable);
        return SocialHttpResponses.noStore(
                SliceResponse.from(requests, FriendRequestSummaryResponse::from)
        );
    }
}
