package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.service.SocialOnboardingQueryService;
import com.ping.backend.service.SocialOnboardingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = SocialOnboardingController.class)
@Import({
        SecurityConfig.class,
        RestAuthenticationEntryPoint.class,
        RestAccessDeniedHandler.class,
        AuthenticatedActorResolver.class,
        SocialApiExceptionHandler.class
})
class SocialOnboardingControllerTest {

    private static final String URL = "/api/v1/users/me/onboarding";
    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private SocialOnboardingQueryService queryService;

    @MockitoBean
    private SocialOnboardingService onboardingService;

    @BeforeEach
    void accountExists() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    @Test
    void statusReturnsAllowlistedNoStoreResponse() throws Exception {
        when(queryService.isOnboardingCompleted(ACTOR_ID)).thenReturn(true);

        mockMvc.perform(get(URL).with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(1)))
                .andExpect(jsonPath("$.completed").value(true));

        verify(queryService).isOnboardingCompleted(ACTOR_ID);
    }

    @Test
    void completeUsesJwtActorAndReturnsEmptyNoStore204() throws Exception {
        mockMvc.perform(post(URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"minhanh"}
                                """))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        verify(onboardingService).completeOnboarding(
                ACTOR_ID,
                "minhanh"
        );
    }

    @Test
    void endpointsRequireAuthentication() throws Exception {
        mockMvc.perform(get(URL))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"minhanh\"}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(queryService, onboardingService);
    }

    @Test
    void deletedActorReturns401BeforeServiceCall() throws Exception {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        mockMvc.perform(get(URL).with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        verifyNoInteractions(queryService);
    }

    @Test
    void completeRejectsActorSpoofingAndUnknownFields() throws Exception {
        assertInvalidBody("""
                {
                  "username":"minhanh",
                  "actorId":"bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
                }
                """);
    }

    @Test
    void completeRejectsMissingNullAndWrongTypeUsername() throws Exception {
        assertInvalidBody("{}");
        assertInvalidBody("{\"username\":null}");
        assertInvalidBody("{\"username\":42}");
    }

    @Test
    void completeRejectsMalformedAndEmptyBodies() throws Exception {
        assertInvalidBody("{\"username\":");

        mockMvc.perform(post(URL)
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void completeUnsupportedContentTypeRetains415Boundary() throws Exception {
        mockMvc.perform(post(URL)
                        .with(actorJwt())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("minhanh"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"));
    }

    private void assertInvalidBody(String body) throws Exception {
        mockMvc.perform(post(URL)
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
