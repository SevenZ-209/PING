package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.service.PingQueryService;
import com.ping.backend.service.PingService;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.UpdatePingCommand;
import com.ping.backend.validation.PublicPaginationValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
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
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = PingController.class)
@Import({
        SecurityConfig.class,
        RestAuthenticationEntryPoint.class,
        RestAccessDeniedHandler.class,
        AuthenticatedActorResolver.class,
        SocialApiExceptionHandler.class,
        PublicPaginationValidator.class
})
class PingControllerTest {

    private static final String BASE_URL = "/api/v1/pings";
    private static final UUID ACTOR_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID FRIEND_ID = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final UUID PING_ID = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private PingService pingService;

    @MockitoBean
    private PingQueryService pingQueryService;

    @BeforeEach
    void setUpActor() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    @Test
    void unauthenticatedAndMissingAccount_returnUnauthorizedWithoutCallingService() throws Exception {
        mockMvc.perform(post(BASE_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Coffee\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}"))
                .andExpect(status().isUnauthorized());

        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Coffee\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        doThrow(new CurrentUserNotFoundException()).when(pingService).cancelPing(ACTOR_ID, PING_ID);
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
        mockMvc.perform(delete(BASE_URL + "/{pingId}", PING_ID).with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void create_appliesCategoryDefaultReturns201AndEnforcesStrictJson() throws Exception {
        when(pingService.createPing(eq(ACTOR_ID), any())).thenReturn(PING_ID);

        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Coffee",
                                  "audienceType": "ALL_FRIENDS",
                                  "durationMinutes": 60
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(1)))
                .andExpect(jsonPath("$.pingId").value(PING_ID.toString()));

        verify(pingService).createPing(ACTOR_ID, new CreatePingCommand(
                "Coffee", PingCategory.OTHER, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));

        Instant startsAt = Instant.parse("2026-06-01T12:30:00Z");
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Study",
                                  "category": "STUDY",
                                  "locationText": "Library",
                                  "note": "Quiet floor",
                                  "audienceType": "SELECTED_FRIENDS",
                                  "recipientIds": ["%s"],
                                  "startsAt": "2026-06-01T12:30:00Z",
                                  "durationMinutes": 120,
                                  "maxParticipants": 4
                                }
                                """.formatted(FRIEND_ID)))
                .andExpect(status().isCreated());

        verify(pingService).createPing(ACTOR_ID, new CreatePingCommand(
                "Study", PingCategory.STUDY, "Library", "Quiet floor",
                PingAudienceType.SELECTED_FRIENDS, List.of(FRIEND_ID), startsAt, 120, 4
        ));

        // Strict JSON rejections: unknown/untrusted actorId, float duration, string duration, bad enum, bad UUID, bad instant
        for (String badJson : List.of(
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"creatorId\":\"" + FRIEND_ID + "\"}",
                "{\"title\":123,\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":15.0}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":\"60\"}",
                "{\"title\":\"A\",\"category\":\"coffee\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"not-a-uuid\"],\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"startsAt\":123456,\"durationMinutes\":60}"
        )) {
            mockMvc.perform(post(BASE_URL)
                            .with(actorJwt())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badJson))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    @Test
    void edit_preservesThreePresenceStatesAndRejectsInvalidPayloads() throws Exception {
        mockMvc.perform(patch(BASE_URL + "/{pingId}", PING_ID)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"locationText\":null}"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        verify(pingService).editPing(ACTOR_ID, PING_ID, new UpdatePingCommand(true, null, false, null));

        mockMvc.perform(patch(BASE_URL + "/{pingId}", PING_ID)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"Bring ID\"}"))
                .andExpect(status().isNoContent());

        verify(pingService).editPing(ACTOR_ID, PING_ID, new UpdatePingCommand(false, null, true, "Bring ID"));

        // Empty PATCH {} delegates to PingService which throws INVALID_REQUEST
        doThrow(new PingException(PingFailureReason.INVALID_REQUEST))
                .when(pingService)
                .editPing(ACTOR_ID, PING_ID, new UpdatePingCommand(false, null, false, null));

        mockMvc.perform(patch(BASE_URL + "/{pingId}", PING_ID)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        for (String badPatch : List.of(
                "null",
                "{\"title\":\"NotEditable\"}",
                "{\"locationText\":123}"
        )) {
            mockMvc.perform(patch(BASE_URL + "/{pingId}", PING_ID)
                            .with(actorJwt())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badPatch))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    @Test
    void cancelJoinLeaveAndErrorMappings_mapAllStatusCodesCodesMessagesAndNoStore() throws Exception {
        mockMvc.perform(delete(BASE_URL + "/{pingId}", PING_ID).with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(""));
        verify(pingService).cancelPing(ACTOR_ID, PING_ID);

        mockMvc.perform(post(BASE_URL + "/{pingId}/join", PING_ID).with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(""));
        verify(pingService).joinPing(ACTOR_ID, PING_ID);

        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", PING_ID).with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(""));
        verify(pingService).leavePing(ACTOR_ID, PING_ID);

        // Malformed path UUID
        mockMvc.perform(post(BASE_URL + "/not-a-uuid/join").with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // PD-10 uniform 404 PING_RECIPIENTS_UNAVAILABLE
        doThrow(new PingException(PingFailureReason.PING_RECIPIENTS_UNAVAILABLE))
                .when(pingService).createPing(eq(ACTOR_ID), any());
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"S\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[\"" + FRIEND_ID + "\"],\"durationMinutes\":60}"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("PING_RECIPIENTS_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("One or more selected recipients are unavailable."));

        // Error mappings on join / leave
        doThrow(new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE))
                .when(pingService).joinPing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", PING_ID).with(actorJwt()))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        doThrow(new PingException(PingFailureReason.PING_FULL))
                .when(pingService).joinPing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", PING_ID).with(actorJwt()))
                .andExpect(status().isConflict())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("PING_FULL"));

        doThrow(new PingLockContentionException(new SQLException("timeout", "55P03")))
                .when(pingService).joinPing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", PING_ID).with(actorJwt()))
                .andExpect(status().isConflict())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("PING_BUSY"));

        doThrow(new PingException(PingFailureReason.CREATOR_CANNOT_LEAVE))
                .when(pingService).leavePing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", PING_ID).with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("CREATOR_CANNOT_LEAVE"));

        doThrow(new PingException(PingFailureReason.PING_NOT_ACTIVE))
                .when(pingService).leavePing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", PING_ID).with(actorJwt()))
                .andExpect(status().isConflict())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("PING_NOT_ACTIVE"));

        doThrow(new PingException(PingFailureReason.PING_NOT_ACCESSIBLE))
                .when(pingService).leavePing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/leave", PING_ID).with(actorJwt()))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));
    }

    @Test
    void edit_rejectsInternalPresencePropertiesWithoutCallingService() throws Exception {
        for (String forgedPatch : List.of(
                "{\"locationProvided\":true}",
                "{\"noteProvided\":true}",
                "{\"locationProvided\":true,\"note\":\"A\"}",
                "{\"noteProvided\":true,\"locationText\":\"Cafe\"}"
        )) {
            mockMvc.perform(patch(BASE_URL + "/{pingId}", PING_ID)
                            .with(actorJwt())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(forgedPatch))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        verifyNoInteractions(pingService);
    }

    @Test
    void create_strictDecodingAndCategoryNullDefault_rejectAllWrongTypesAndMalformedJson() throws Exception {
        when(pingService.createPing(eq(ACTOR_ID), any())).thenReturn(PING_ID);

        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "title": "Coffee",
                                  "category": null,
                                  "audienceType": "ALL_FRIENDS",
                                  "durationMinutes": 60
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"));

        verify(pingService).createPing(ACTOR_ID, new CreatePingCommand(
                "Coffee", PingCategory.OTHER, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));

        for (String invalidPayload : List.of(
                "{\"title\":\"A\",\"audienceType\":\"EVERYONE\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":1,\"durationMinutes\":60}",
                "{\"title\":\"A\",\"category\":2,\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":true}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":2147483648}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"maxParticipants\":2.5}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"maxParticipants\":\"2\"}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"startsAt\":\"not-a-timestamp\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":\"not-array\",\"durationMinutes\":60}",
                "{\"title\":\"A\",\"audienceType\":\"SELECTED_FRIENDS\",\"recipientIds\":[123],\"durationMinutes\":60}",
                "{",
                "[]",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"actorId\":\"" + FRIEND_ID + "\"}",
                "{\"title\":\"A\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"status\":\"CANCELLED\"}"
        )) {
            mockMvc.perform(post(BASE_URL)
                            .with(actorJwt())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalidPayload))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
    }

    @Test
    void errorMappingsAndCacheControl_coverRemainingPingReasonsUnexpectedFailureAnd415() throws Exception {
        doThrow(new PingException(PingFailureReason.CREATOR_CANNOT_JOIN))
                .when(pingService).joinPing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", PING_ID).with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("CREATOR_CANNOT_JOIN"));

        doThrow(new PingException(PingFailureReason.INVALID_PING_TITLE))
                .when(pingService).createPing(eq(ACTOR_ID), any());
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"   \",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("INVALID_PING_TITLE"));

        doThrow(new PingException(PingFailureReason.INVALID_PING_CAPACITY))
                .when(pingService).createPing(eq(ACTOR_ID), any());
        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Cap\",\"audienceType\":\"ALL_FRIENDS\",\"durationMinutes\":60,\"maxParticipants\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("INVALID_PING_CAPACITY"));

        mockMvc.perform(post(BASE_URL)
                        .with(actorJwt())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        doThrow(new RuntimeException("SQLSTATE 42P01 internal detail"))
                .when(pingService).joinPing(ACTOR_ID, PING_ID);
        mockMvc.perform(post(BASE_URL + "/{pingId}/join", PING_ID).with(actorJwt()))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("An unexpected error occurred."));
    }

    private static RequestPostProcessor actorJwt() {
        return jwt().jwt(token -> token.subject(ACTOR_ID.toString()));
    }
}
