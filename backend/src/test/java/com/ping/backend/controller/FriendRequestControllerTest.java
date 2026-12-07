package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.service.FriendRequestQueryService;
import com.ping.backend.service.FriendRequestService;
import com.ping.backend.service.model.FriendRequestSummary;
import com.ping.backend.validation.PublicPaginationValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = FriendRequestController.class)
@Import({
        SecurityConfig.class,
        RestAuthenticationEntryPoint.class,
        RestAccessDeniedHandler.class,
        AuthenticatedActorResolver.class,
        SocialApiExceptionHandler.class,
        PublicPaginationValidator.class
})
class FriendRequestControllerTest {

    private static final String BASE_URL = "/api/v1/friend-requests";
    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );
    private static final UUID RECIPIENT_ID = UUID.fromString(
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    );
    private static final UUID REQUEST_ID = UUID.fromString(
            "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
    );
    private static final Instant CREATED_AT = Instant.parse(
            "2026-12-07T05:00:00Z"
    );

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private FriendRequestService friendRequestService;

    @MockitoBean
    private FriendRequestQueryService friendRequestQueryService;

    @BeforeEach
    void accountExists() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    @Test
    void allSixEndpointsRequireAuthentication() throws Exception {
        mockMvc.perform(post(BASE_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"recipientId\":\"" + RECIPIENT_ID + "\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(BASE_URL + "/incoming"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(BASE_URL + "/outgoing"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(BASE_URL + "/{requestId}/accept", REQUEST_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(BASE_URL + "/{requestId}/decline", REQUEST_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete(BASE_URL + "/{requestId}", REQUEST_ID))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(friendRequestService, friendRequestQueryService);
    }

    @Test
    void deletedActorReturns401BeforeServiceCall() throws Exception {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        mockMvc.perform(get(BASE_URL + "/incoming").with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"recipientId\":\"" + RECIPIENT_ID + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        verifyNoInteractions(friendRequestService, friendRequestQueryService);
    }

    @Test
    void sendUsesJwtActorAndReturnsAllowlistedNoStore201() throws Exception {
        when(friendRequestService.send(ACTOR_ID, RECIPIENT_ID))
                .thenReturn(REQUEST_ID);

        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .param("actorId", RECIPIENT_ID.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"recipientId\":\"" + RECIPIENT_ID + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(1)))
                .andExpect(jsonPath("$.requestId")
                        .value(REQUEST_ID.toString()));

        verify(friendRequestService).send(ACTOR_ID, RECIPIENT_ID);
    }

    @Test
    void sendRejectsInvalidUuidSpoofingUnknownMissingMalformedAndEmptyBodies()
            throws Exception {
        assertInvalidSend("{}");
        assertInvalidSend("{\"recipientId\":null}");
        assertInvalidSend("{\"recipientId\":123}");
        assertInvalidSend("{\"recipientId\":true}");
        assertInvalidSend("{\"recipientId\":\"not-a-uuid\"}");
        assertInvalidSend(
                "{\"recipientId\":\"550e8400-e29b-41d4-a716-44665544000\"}"
        );
        assertInvalidSend(
                "{\"recipientId\":\" " + RECIPIENT_ID + "\"}");
        assertInvalidSend("{\"recipientId\":\"" + RECIPIENT_ID
                + "\",\"actorId\":\"" + RECIPIENT_ID + "\"}");
        assertInvalidSend("{\"recipientId\":\"" + RECIPIENT_ID
                + "\",\"requesterId\":\"" + RECIPIENT_ID + "\"}");
        assertInvalidSend("{\"recipientId\":\"" + RECIPIENT_ID
                + "\",\"viewerId\":\"" + RECIPIENT_ID + "\"}");
        assertInvalidSend("{\"recipientId\":\"" + RECIPIENT_ID
                + "\",\"extra\":\"value\"}");
        assertInvalidSend("{\"recipientId\":");

        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        verifyNoInteractions(friendRequestService);
    }

    @Test
    void sendUnsupportedContentTypeRetainsHttp415Boundary() throws Exception {
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(RECIPIENT_ID.toString()))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"));

        verifyNoInteractions(friendRequestService);
    }

    @Test
    void incomingAndOutgoingUseDefaultAndCustomPaginationAndExactAllowlist()
            throws Exception {
        PageRequest defaultPage = PageRequest.of(0, 20);
        FriendRequestSummary first = new FriendRequestSummary(
                REQUEST_ID,
                RECIPIENT_ID,
                "minhanh",
                "Minh Anh",
                CREATED_AT
        );
        when(friendRequestQueryService.getIncomingRequests(
                ACTOR_ID,
                defaultPage
        )).thenReturn(new SliceImpl<>(List.of(first), defaultPage, false));

        mockMvc.perform(get(BASE_URL + "/incoming").with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(5)))
                .andExpect(jsonPath("$.items[0].requestId")
                        .value(REQUEST_ID.toString()))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(RECIPIENT_ID.toString()))
                .andExpect(jsonPath("$.items[0].username").value("minhanh"))
                .andExpect(jsonPath("$.items[0].displayName").value("Minh Anh"))
                .andExpect(jsonPath("$.items[0].createdAt")
                        .value("2026-12-07T05:00:00Z"))
                .andExpect(jsonPath("$.items[0].avatarObjectKey")
                        .doesNotExist())
                .andExpect(jsonPath("$.items[0].email").doesNotExist());

        PageRequest customPage = PageRequest.of(1, 5);
        UUID secondRequestId = UUID.randomUUID();
        UUID secondUserId = UUID.randomUUID();
        FriendRequestSummary second = new FriendRequestSummary(
                secondRequestId,
                secondUserId,
                "tuan",
                "Tuan",
                CREATED_AT.plusSeconds(60)
        );
        when(friendRequestQueryService.getOutgoingRequests(
                ACTOR_ID,
                customPage
        )).thenReturn(new SliceImpl<>(
                List.of(first, second),
                customPage,
                true
        ));

        mockMvc.perform(get(BASE_URL + "/outgoing")
                        .with(actorJwt())
                        .param("page", "1")
                        .param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items[0].requestId")
                        .value(REQUEST_ID.toString()))
                .andExpect(jsonPath("$.items[1].requestId")
                        .value(secondRequestId.toString()));

        verify(friendRequestQueryService).getIncomingRequests(
                ACTOR_ID,
                defaultPage
        );
        verify(friendRequestQueryService).getOutgoingRequests(
                ACTOR_ID,
                customPage
        );
    }

    @Test
    void incomingAndOutgoingRejectInvalidPaginationAndCallerSort()
            throws Exception {
        for (String path : List.of("/incoming", "/outgoing")) {
            mockMvc.perform(get(BASE_URL + path)
                            .with(actorJwt())
                            .param("page", "-1"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(BASE_URL + path)
                            .with(actorJwt())
                            .param("size", "51"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(BASE_URL + path)
                            .with(actorJwt())
                            .param("page", "201")
                            .param("size", "50"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(BASE_URL + path)
                            .with(actorJwt())
                            .param("sort", "createdAt,desc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(BASE_URL + path)
                            .with(actorJwt())
                            .param("sort", ""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(BASE_URL + path)
                            .with(actorJwt())
                            .param("page", "abc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }

        verifyNoInteractions(friendRequestQueryService);
    }

    @Test
    void acceptDeclineAndCancelReturnEmptyNoStore204WithoutExposingIds()
            throws Exception {
        when(friendRequestService.accept(ACTOR_ID, REQUEST_ID))
                .thenReturn(UUID.randomUUID());

        mockMvc.perform(post(BASE_URL + "/{requestId}/accept", REQUEST_ID)
                        .with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        mockMvc.perform(post(BASE_URL + "/{requestId}/decline", REQUEST_ID)
                        .with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        mockMvc.perform(delete(BASE_URL + "/{requestId}", REQUEST_ID)
                        .with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        verify(friendRequestService).accept(ACTOR_ID, REQUEST_ID);
        verify(friendRequestService).decline(ACTOR_ID, REQUEST_ID);
        verify(friendRequestService).cancel(ACTOR_ID, REQUEST_ID);
    }

    @Test
    void malformedPathUuidsReturnInvalidRequest() throws Exception {
        mockMvc.perform(post(BASE_URL + "/not-a-uuid/accept")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(post(BASE_URL + "/not-a-uuid/decline")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(delete(BASE_URL + "/not-a-uuid")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        verifyNoInteractions(friendRequestService);
    }

    @Test
    void approvedBusinessExceptionsUseExpectedHttpMappings()
            throws Exception {
        assertSendReason(
                FriendRequestFailureReason.SELF_REQUEST,
                400,
                "SELF_REQUEST"
        );
        assertSendReason(
                FriendRequestFailureReason.ACTOR_NOT_ELIGIBLE,
                403,
                "ACTOR_NOT_ELIGIBLE"
        );
        assertSendReason(
                FriendRequestFailureReason.TARGET_UNAVAILABLE,
                404,
                "TARGET_UNAVAILABLE"
        );
        assertSendReason(
                FriendRequestFailureReason.ALREADY_FRIENDS,
                409,
                "ALREADY_FRIENDS"
        );
        assertSendReason(
                FriendRequestFailureReason.PENDING_REQUEST_EXISTS,
                409,
                "PENDING_REQUEST_EXISTS"
        );
        assertSendReason(
                FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE,
                409,
                "DECLINE_COOLDOWN_ACTIVE"
        );

        doThrow(new FriendRequestException(
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        )).when(friendRequestService).decline(ACTOR_ID, REQUEST_ID);
        mockMvc.perform(post(BASE_URL + "/{requestId}/decline", REQUEST_ID)
                        .with(actorJwt()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_ACCESSIBLE"));

        doThrow(new FriendRequestException(
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        )).when(friendRequestService).cancel(ACTOR_ID, REQUEST_ID);
        mockMvc.perform(delete(BASE_URL + "/{requestId}", REQUEST_ID)
                        .with(actorJwt()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_NOT_PENDING"));

        doThrow(new RelationshipLockContentionException(
                new SQLException("timeout", "55P03")
        )).when(friendRequestService).accept(ACTOR_ID, REQUEST_ID);
        mockMvc.perform(post(BASE_URL + "/{requestId}/accept", REQUEST_ID)
                        .with(actorJwt()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RELATIONSHIP_BUSY"))
                .andExpect(jsonPath("$.message").value(
                        "The relationship is temporarily busy. "
                                + "Please try again."
                ));
    }

    private void assertSendReason(
            FriendRequestFailureReason reason,
            int statusCode,
            String code
    ) throws Exception {
        doThrow(new FriendRequestException(reason))
                .when(friendRequestService)
                .send(ACTOR_ID, RECIPIENT_ID);

        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"recipientId\":\"" + RECIPIENT_ID + "\"}"))
                .andExpect(status().is(statusCode))
                .andExpect(jsonPath("$.code").value(code));
    }

    private void assertInvalidSend(String body) throws Exception {
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private RequestPostProcessor actorJwt() {
        return jwt().jwt(builder -> builder.subject(ACTOR_ID.toString()));
    }
}
