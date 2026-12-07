package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.service.SocialProfileQueryService;
import com.ping.backend.service.SocialProfileService;
import com.ping.backend.service.model.OwnSocialProfile;
import com.ping.backend.service.model.VisibleSocialProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.OptionalLong;
import java.util.UUID;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = SocialProfileController.class)
@Import({
        SecurityConfig.class,
        RestAuthenticationEntryPoint.class,
        RestAccessDeniedHandler.class,
        AuthenticatedActorResolver.class,
        SocialApiExceptionHandler.class
})
class SocialProfileControllerTest {

    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );
    private static final UUID TARGET_ID = UUID.fromString(
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    );
    private static final String OWN_URL = "/api/v1/users/me/profile";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private SocialProfileQueryService queryService;

    @MockitoBean
    private SocialProfileService profileService;

    @BeforeEach
    void accountExists() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    @Test
    void ownProfileReturnsExactAllowlistAndRawZero() throws Exception {
        when(queryService.getOwnSocialProfile(ACTOR_ID)).thenReturn(
                new OwnSocialProfile(
                        ACTOR_ID,
                        "actor",
                        "Actor",
                        null,
                        "private/avatar-key",
                        FriendListVisibility.PRIVATE,
                        0
                )
        );

        mockMvc.perform(get(OWN_URL).with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(6)))
                .andExpect(jsonPath("$.userId").value(ACTOR_ID.toString()))
                .andExpect(jsonPath("$.username").value("actor"))
                .andExpect(jsonPath("$.displayName").value("Actor"))
                .andExpect(jsonPath("$.bio").value((Object) null))
                .andExpect(jsonPath("$.friendListVisibility")
                        .value("PRIVATE"))
                .andExpect(jsonPath("$.friendCount").value(0))
                .andExpect(jsonPath("$.avatarObjectKey").doesNotExist());
    }

    @Test
    void visibleProfileReturnsExactAllowlistAndExplicitHiddenCount()
            throws Exception {
        when(queryService.getVisibleSocialProfile(ACTOR_ID, TARGET_ID))
                .thenReturn(new VisibleSocialProfile(
                        TARGET_ID,
                        "target",
                        "Target",
                        null,
                        "private/avatar-key",
                        OptionalLong.empty()
                ));

        mockMvc.perform(get("/api/v1/users/{userId}/profile", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", aMapWithSize(5)))
                .andExpect(jsonPath("$.userId").value(TARGET_ID.toString()))
                .andExpect(jsonPath("$.bio").value((Object) null))
                .andExpect(jsonPath("$.friendCount").value((Object) null))
                .andExpect(jsonPath("$.friendListVisibility").doesNotExist())
                .andExpect(jsonPath("$.avatarObjectKey").doesNotExist());
    }

    @Test
    void visibleProfilePreservesNumericZero() throws Exception {
        when(queryService.getVisibleSocialProfile(ACTOR_ID, TARGET_ID))
                .thenReturn(new VisibleSocialProfile(
                        TARGET_ID,
                        "target",
                        "Target",
                        "Bio",
                        null,
                        OptionalLong.of(0)
                ));

        mockMvc.perform(get("/api/v1/users/{userId}/profile", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.friendCount").value(0));
    }

    @Test
    void staticMeRouteTakesPrecedenceOverUuidRoute() throws Exception {
        when(queryService.getOwnSocialProfile(ACTOR_ID)).thenReturn(
                new OwnSocialProfile(
                        ACTOR_ID,
                        "actor",
                        "Actor",
                        null,
                        null,
                        FriendListVisibility.PRIVATE,
                        0
                )
        );

        mockMvc.perform(get(OWN_URL).with(actorJwt()))
                .andExpect(status().isOk());

        verify(queryService).getOwnSocialProfile(ACTOR_ID);
    }

    @Test
    void malformedUuidUsesSanitizedInvalidRequest() throws Exception {
        mockMvc.perform(get("/api/v1/users/not-a-uuid/profile")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void updatesUseJwtActorAndReturnEmptyNoStore204() throws Exception {
        mockMvc.perform(patch(OWN_URL + "/display-name")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\":\"Nguyễn Minh Anh\"}"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        mockMvc.perform(patch(OWN_URL + "/bio")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bio\":\"Coffee and coding.\"}"))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        verify(profileService).updateDisplayName(
                ACTOR_ID,
                "Nguyễn Minh Anh"
        );
        verify(profileService).updateBio(ACTOR_ID, "Coffee and coding.");
    }

    @Test
    void bioExplicitNullIsForwardedForClearing() throws Exception {
        mockMvc.perform(patch(OWN_URL + "/bio")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bio\":null}"))
                .andExpect(status().isNoContent());

        verify(profileService).updateBio(ACTOR_ID, null);
    }

    @Test
    void bioMissingWrongTypeAndUnknownFieldAreRejected() throws Exception {
        assertInvalidBio("{}");
        assertInvalidBio("{\"bio\":42}");
        assertInvalidBio("{\"bio\":\"Valid\",\"viewerId\":\"x\"}");

        verifyNoInteractions(profileService);
    }

    @Test
    void displayNameMissingNullWrongTypeAndUnknownFieldAreRejected()
            throws Exception {
        assertInvalidDisplayName("{}");
        assertInvalidDisplayName("{\"displayName\":null}");
        assertInvalidDisplayName("{\"displayName\":42}");
        assertInvalidDisplayName("""
                {"displayName":"Valid","actorId":"spoofed"}
                """);

        verifyNoInteractions(profileService);
    }

    @Test
    void malformedAndEmptyBodiesAreRejected() throws Exception {
        assertInvalidBio("{\"bio\":");
        mockMvc.perform(patch(OWN_URL + "/display-name")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void actualMutationRouteRetainsPreController415Boundary()
            throws Exception {
        mockMvc.perform(patch(OWN_URL + "/bio")
                        .with(actorJwt())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("Bio"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"));
    }

    @Test
    void allFourProfileRoutesRequireAuthentication() throws Exception {
        mockMvc.perform(get(OWN_URL)).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/users/{userId}/profile", TARGET_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(patch(OWN_URL + "/display-name")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\":\"Actor\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(patch(OWN_URL + "/bio")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bio\":null}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void deletedActorReturns401BeforeProfileServiceCall() throws Exception {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        mockMvc.perform(get(OWN_URL).with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        verifyNoInteractions(queryService);
    }

    private void assertInvalidBio(String body) throws Exception {
        mockMvc.perform(patch(OWN_URL + "/bio")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private void assertInvalidDisplayName(String body) throws Exception {
        mockMvc.perform(patch(OWN_URL + "/display-name")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor
            actorJwt() {
        return jwt().jwt(builder -> builder.subject(ACTOR_ID.toString()));
    }
}
