package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingEffectiveStatus;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.service.PingQueryService;
import com.ping.backend.service.PingService;
import com.ping.backend.service.model.PingDetail;
import com.ping.backend.service.model.PingFeedItem;
import com.ping.backend.service.model.PingParticipantsPage;
import com.ping.backend.service.model.PingUserSummary;
import com.ping.backend.validation.PublicPaginationValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
class PingReadControllerTest {

    private static final String BASE_URL = "/api/v1/pings";
    private static final UUID VIEWER_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID CREATOR_ID = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final UUID JOINER_1 = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");
    private static final UUID JOINER_2 = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd");
    private static final UUID PING_1 = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID PING_2 = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00Z");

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
        when(userRepository.existsById(VIEWER_ID)).thenReturn(true);
    }

    @Test
    void authenticationMissingAccountEligibilityAndInvalidPathUuid() throws Exception {
        mockMvc.perform(get(BASE_URL + "/feed"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mockMvc.perform(get(BASE_URL + "/{pingId}", PING_1))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(BASE_URL + "/{pingId}/participants", PING_1))
                .andExpect(status().isUnauthorized());

        when(userRepository.existsById(VIEWER_ID)).thenReturn(false);
        mockMvc.perform(get(BASE_URL + "/feed").with(viewerJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        when(userRepository.existsById(VIEWER_ID)).thenReturn(true);
        when(pingQueryService.getPingDetail(VIEWER_ID, PING_1))
                .thenThrow(new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE));
        mockMvc.perform(get(BASE_URL + "/{pingId}", PING_1).with(viewerJwt()))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        mockMvc.perform(get(BASE_URL + "/not-a-uuid").with(viewerJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void paginationDefaultsBoundsAndInvalidInputs_doNotInvokeQueryService() throws Exception {
        when(pingQueryService.getActiveFeed(VIEWER_ID, PageRequest.of(0, 20)))
                .thenReturn(new SliceImpl<>(List.of(), PageRequest.of(0, 20), false));

        // Omitted pagination + untrusted viewerId query param ignored in favor of JWT subject
        mockMvc.perform(get(BASE_URL + "/feed?viewerId=" + CREATOR_ID).with(viewerJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false));
        verify(pingQueryService).getActiveFeed(VIEWER_ID, PageRequest.of(0, 20));

        when(pingQueryService.getActiveFeed(VIEWER_ID, PageRequest.of(200, 50)))
                .thenReturn(new SliceImpl<>(List.of(), PageRequest.of(200, 50), false));
        mockMvc.perform(get(BASE_URL + "/feed?page=200&size=50").with(viewerJwt()))
                .andExpect(status().isOk());

        for (String badQuery : List.of(
                "?page=-1",
                "?size=0",
                "?size=-5",
                "?size=51",
                "?page=201&size=50",
                "?page=999999999&size=50",
                "?sort=createdAt,desc"
        )) {
            mockMvc.perform(get(BASE_URL + "/feed" + badQuery).with(viewerJwt()))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
        }

        mockMvc.perform(get(BASE_URL + "/feed?page=abc").with(viewerJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void feedDetailAndParticipants_serializeExactAllowlistsEnumsNullableFieldsAndErrors() throws Exception {
        PingUserSummary creator = new PingUserSummary(CREATOR_ID, "host_user", "Host Name");
        PingUserSummary joiner1 = new PingUserSummary(JOINER_1, "alice", "Alice");
        PingUserSummary joiner2 = new PingUserSummary(JOINER_2, "bob", "Bob");

        // 1. Feed with exact allowlists (14 keys per item, 3 keys per creator, 4 keys per SliceResponse)
        PingFeedItem item1 = new PingFeedItem(
                PING_1, creator, "Morning Coffee", PingCategory.COFFEE, "Cafe",
                PingAudienceType.ALL_FRIENDS, T0.plusSeconds(300), T0.plusSeconds(3600), T0,
                4, 2L, false, true
        );
        PingFeedItem item2 = new PingFeedItem(
                PING_2, creator, "Study", PingCategory.STUDY, null,
                PingAudienceType.SELECTED_FRIENDS, null, T0.plusSeconds(7200), T0.minusSeconds(60),
                null, 1L, true, false
        );
        when(pingQueryService.getActiveFeed(VIEWER_ID, PageRequest.of(0, 2)))
                .thenReturn(new SliceImpl<>(List.of(item1, item2), PageRequest.of(0, 2), true));

        mockMvc.perform(get(BASE_URL + "/feed?page=0&size=2").with(viewerJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(14)))
                .andExpect(jsonPath("$.items[0].pingId").value(PING_1.toString()))
                .andExpect(jsonPath("$.items[0].creator", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].creator.userId").value(CREATOR_ID.toString()))
                .andExpect(jsonPath("$.items[0].creator.username").value("host_user"))
                .andExpect(jsonPath("$.items[0].creator.displayName").value("Host Name"))
                .andExpect(jsonPath("$.items[0].effectiveStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.items[0].visibleParticipantCount").value(2))
                .andExpect(jsonPath("$.items[0].canJoin").value(true))
                .andExpect(jsonPath("$.items[1].locationText").value(nullValue()))
                .andExpect(jsonPath("$.items[1].startsAt").value(nullValue()))
                .andExpect(jsonPath("$.items[1].maxParticipants").value(nullValue()));

        // 2. Detail (17 keys, exact creator 3 keys) + uniform 404 PING_NOT_ACCESSIBLE
        PingDetail cancelledDetail = new PingDetail(
                PING_1, creator, "Morning Coffee", PingCategory.COFFEE, "Cafe", "Note",
                PingAudienceType.ALL_FRIENDS, PingEffectiveStatus.CANCELLED,
                null, T0.plusSeconds(3600), T0.plusSeconds(60), T0, T0.plusSeconds(60),
                4, 3L, true, false
        );
        when(pingQueryService.getPingDetail(VIEWER_ID, PING_1)).thenReturn(cancelledDetail);
        mockMvc.perform(get(BASE_URL + "/{pingId}", PING_1).with(viewerJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(17)))
                .andExpect(jsonPath("$.creator", aMapWithSize(3)))
                .andExpect(jsonPath("$.effectiveStatus").value("CANCELLED"))
                .andExpect(jsonPath("$.note").value("Note"))
                .andExpect(jsonPath("$.cancelledAt").value(T0.plusSeconds(60).toString()));

        when(pingQueryService.getPingDetail(VIEWER_ID, PING_2))
                .thenThrow(new PingException(PingFailureReason.PING_NOT_ACCESSIBLE));
        mockMvc.perform(get(BASE_URL + "/{pingId}", PING_2).with(viewerJwt()))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("PING_NOT_ACCESSIBLE"));

        // 3. Participants (4 top-level SliceResponse keys, joiners-only ordered PingUserSummaryResponse items)
        PingParticipantsPage page = new PingParticipantsPage(
                PING_1,
                creator,
                3L,
                new SliceImpl<>(List.of(joiner1, joiner2), PageRequest.of(0, 20), false)
        );
        when(pingQueryService.getParticipants(VIEWER_ID, PING_1, PageRequest.of(0, 20))).thenReturn(page);
        mockMvc.perform(get(BASE_URL + "/{pingId}/participants", PING_1).with(viewerJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].userId").value(JOINER_1.toString()))
                .andExpect(jsonPath("$.items[0].username").value("alice"))
                .andExpect(jsonPath("$.items[0].displayName").value("Alice"))
                .andExpect(jsonPath("$.items[1].userId").value(JOINER_2.toString()))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.pingId").doesNotExist())
                .andExpect(jsonPath("$.creator").doesNotExist())
                .andExpect(jsonPath("$.visibleParticipantCount").doesNotExist())
                .andExpect(jsonPath("$.participants").doesNotExist())
                .andExpect(jsonPath("$.totalCount").doesNotExist());

        // Empty joiner slice also uses pure SliceResponse envelope
        PingParticipantsPage emptyPage = new PingParticipantsPage(
                PING_1,
                creator,
                1L,
                new SliceImpl<>(List.of(), PageRequest.of(0, 20), false)
        );
        when(pingQueryService.getParticipants(VIEWER_ID, PING_1, PageRequest.of(0, 20))).thenReturn(emptyPage);
        mockMvc.perform(get(BASE_URL + "/{pingId}/participants", PING_1).with(viewerJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.items.length()").value(0))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.creator").doesNotExist());

        // 4. Unexpected runtime error -> sanitized 500 INTERNAL_ERROR with no-store
        when(pingQueryService.getPingDetail(VIEWER_ID, PING_1))
                .thenThrow(new RuntimeException("internal db message"));
        mockMvc.perform(get(BASE_URL + "/{pingId}", PING_1).with(viewerJwt()))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("An unexpected error occurred."));
    }

    private static RequestPostProcessor viewerJwt() {
        return jwt().jwt(token -> token.subject(VIEWER_ID.toString()));
    }
}
