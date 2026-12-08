package com.ping.backend.controller;

import com.ping.backend.dto.SliceResponse;
import com.ping.backend.dto.ping.CreatePingRequest;
import com.ping.backend.dto.ping.CreatePingResponse;
import com.ping.backend.dto.ping.EditPingRequest;
import com.ping.backend.dto.ping.PingDetailResponse;
import com.ping.backend.dto.ping.PingUserSummaryResponse;
import com.ping.backend.dto.ping.PingSummaryResponse;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.service.PingQueryService;
import com.ping.backend.service.PingService;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.PingDetail;
import com.ping.backend.service.model.PingFeedItem;
import com.ping.backend.service.model.PingParticipantsPage;
import com.ping.backend.service.model.UpdatePingCommand;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.UUID;

@SocialApiController
@RequestMapping("/api/v1/pings")
public class PingController {

    private final AuthenticatedActorResolver actorResolver;
    private final PublicPaginationValidator paginationValidator;
    private final PingService pingService;
    private final PingQueryService pingQueryService;

    public PingController(
            AuthenticatedActorResolver actorResolver,
            PublicPaginationValidator paginationValidator,
            PingService pingService,
            PingQueryService pingQueryService
    ) {
        this.actorResolver = actorResolver;
        this.paginationValidator = paginationValidator;
        this.pingService = pingService;
        this.pingQueryService = pingQueryService;
    }

    @GetMapping("/feed")
    public ResponseEntity<SliceResponse<PingSummaryResponse>> getFeed(
            @AuthenticationPrincipal Jwt jwt,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort
    ) {
        UUID viewerId = actorResolver.requireExistingActor(jwt);
        Pageable pageable = paginationValidator.create(page, size, sort);
        Slice<PingFeedItem> feed = pingQueryService.getActiveFeed(viewerId, pageable);
        return SocialHttpResponses.noStore(
                SliceResponse.from(feed, PingSummaryResponse::from)
        );
    }

    @GetMapping("/{pingId}")
    public ResponseEntity<PingDetailResponse> getDetail(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pingId
    ) {
        UUID viewerId = actorResolver.requireExistingActor(jwt);
        PingDetail detail = pingQueryService.getPingDetail(viewerId, pingId);
        return SocialHttpResponses.noStore(PingDetailResponse.from(detail));
    }

    @GetMapping("/{pingId}/participants")
    public ResponseEntity<SliceResponse<PingUserSummaryResponse>> getParticipants(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pingId,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @RequestParam(required = false) String sort
    ) {
        UUID viewerId = actorResolver.requireExistingActor(jwt);
        Pageable pageable = paginationValidator.create(page, size, sort);
        PingParticipantsPage participantsPage = pingQueryService.getParticipants(
                viewerId,
                pingId,
                pageable
        );
        return SocialHttpResponses.noStore(
                SliceResponse.from(participantsPage.participants(), PingUserSummaryResponse::from)
        );
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CreatePingResponse> create(
            @AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody CreatePingRequest request
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        PingCategory category = request.category() == null
                ? PingCategory.OTHER
                : request.category();
        UUID pingId = pingService.createPing(actorId, new CreatePingCommand(
                request.title(),
                category,
                request.locationText(),
                request.note(),
                request.audienceType(),
                request.recipientIds(),
                request.startsAt(),
                request.durationMinutes(),
                request.maxParticipants()
        ));
        return SocialHttpResponses.noStoreCreated(new CreatePingResponse(pingId));
    }

    @PatchMapping(
            path = "/{pingId}",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<Void> edit(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pingId,
            @Valid @RequestBody EditPingRequest request
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        pingService.editPing(actorId, pingId, new UpdatePingCommand(
                request.isLocationProvided(),
                request.getLocationText(),
                request.isNoteProvided(),
                request.getNote()
        ));
        return SocialHttpResponses.noStoreNoContent();
    }

    @DeleteMapping("/{pingId}")
    public ResponseEntity<Void> cancel(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pingId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        pingService.cancelPing(actorId, pingId);
        return SocialHttpResponses.noStoreNoContent();
    }

    @PostMapping("/{pingId}/join")
    public ResponseEntity<Void> join(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pingId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        pingService.joinPing(actorId, pingId);
        return SocialHttpResponses.noStoreNoContent();
    }

    @PostMapping("/{pingId}/leave")
    public ResponseEntity<Void> leave(
            @AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID pingId
    ) {
        UUID actorId = actorResolver.requireExistingActor(jwt);
        pingService.leavePing(actorId, pingId);
        return SocialHttpResponses.noStoreNoContent();
    }
}
