package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.exception.UserDiscoveryException;
import com.ping.backend.exception.UserDiscoveryFailureReason;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.serialization.StrictStringDeserializer;
import com.ping.backend.serialization.StrictJsonRequest;
import com.ping.backend.serialization.StrictUuidDeserializer;
import com.ping.backend.validation.PublicPaginationValidator;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = SocialHttpInfrastructureMvcTest.TestController.class)
@Import({
        SecurityConfig.class,
        RestAuthenticationEntryPoint.class,
        RestAccessDeniedHandler.class,
        AuthenticatedActorResolver.class,
        PublicPaginationValidator.class,
        SocialApiExceptionHandler.class,
        SocialHttpInfrastructureMvcTest.TestController.class
})
class SocialHttpInfrastructureMvcTest {

    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );
    private static final UUID CLIENT_ACTOR_ID = UUID.fromString(
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    );

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserRepository userRepository;

    @BeforeEach
    void accountExists() {
        when(userRepository.existsById(any(UUID.class))).thenReturn(true);
    }

    @Test
    void actorEndpoint_usesJwtSubjectAndIgnoresClientActorParameter()
            throws Exception {
        mockMvc.perform(get("/api/v1/test/social/actor")
                        .param("actorId", CLIENT_ACTOR_ID.toString())
                        .with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.actorId")
                        .value(ACTOR_ID.toString()));
    }

    @Test
    void actorEndpoint_missingAccountReturnsExistingUnauthorizedContract()
            throws Exception {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        mockMvc.perform(get("/api/v1/test/social/actor").with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message")
                        .value("Authentication is required"));
    }

    @Test
    void socialEndpoint_missingAuthenticationUsesSecurityContract()
            throws Exception {
        mockMvc.perform(get("/api/v1/test/social/cache"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void actorNotEligible_existingAccountReturns403() throws Exception {
        mockMvc.perform(get("/api/v1/test/social/ineligible")
                        .with(actorJwt()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code")
                        .value("ACTOR_NOT_ELIGIBLE"));
    }

    @Test
    void actorNotEligible_deletedAccountReturns401() throws Exception {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        mockMvc.perform(get("/api/v1/test/social/ineligible")
                        .with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void strictBody_acceptsCanonicalValues() throws Exception {
        mockMvc.perform(post("/api/v1/test/social/strict")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Alice",
                                  "targetId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                                  "visibility": "FRIENDS_ONLY"
                                }
                                """))
                .andExpect(status().isOk());
    }

    @Test
    void strictBody_rejectsUnknownProperties() throws Exception {
        assertInvalidBody("""
                {
                  "name": "Alice",
                  "targetId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                  "visibility": "PUBLIC",
                  "actorId": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
                }
                """);
    }

    @Test
    void strictBody_rejectsWrongStringTokenType() throws Exception {
        assertInvalidBody("""
                {
                  "name": 42,
                  "targetId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                  "visibility": "PUBLIC"
                }
                """);
    }

    @Test
    void strictBody_rejectsWrongUuidTokenType() throws Exception {
        assertInvalidBody("""
                {
                  "name": "Alice",
                  "targetId": 42,
                  "visibility": "PUBLIC"
                }
                """);
    }

    @Test
    void strictBody_rejectsNumericEnumOrdinal() throws Exception {
        assertInvalidBody("""
                {
                  "name": "Alice",
                  "targetId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                  "visibility": 2
                }
                """);
    }

    @Test
    void strictBody_rejectsInvalidEnumName() throws Exception {
        assertInvalidBody("""
                {
                  "name": "Alice",
                  "targetId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                  "visibility": "FRIENDS"
                }
                """);
    }

    @Test
    void strictBody_rejectsMissingRequiredField() throws Exception {
        assertInvalidBody("""
                {
                  "targetId": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                  "visibility": "PUBLIC"
                }
                """);
    }

    @Test
    void strictBody_rejectsMalformedJson() throws Exception {
        assertInvalidBody("{" + "\"name\":");
    }

    @Test
    void strictBody_rejectsMissingBody() throws Exception {
        mockMvc.perform(post("/api/v1/test/social/strict")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void strictBody_rejectsUnsupportedContentType() throws Exception {
        mockMvc.perform(post("/api/v1/test/social/strict")
                        .with(actorJwt())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("not-json"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"));
    }

    @Test
    void uuidPath_rejectsInvalidValue() throws Exception {
        mockMvc.perform(get("/api/v1/test/social/uuid/not-a-uuid")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void pagination_rejectsInvalidNumericInput() throws Exception {
        mockMvc.perform(get("/api/v1/test/social/page")
                        .param("page", "not-a-number")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void pagination_rejectsInvalidRange() throws Exception {
        mockMvc.perform(get("/api/v1/test/social/page")
                        .param("page", "201")
                        .param("size", "50")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_PAGINATION"));
    }

    @Test
    void pagination_rejectsCallerSort() throws Exception {
        mockMvc.perform(get("/api/v1/test/social/page")
                        .param("sort", "username,asc")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_PAGINATION"));
    }

    @Test
    void missingRequiredQueryParameterReturnsInvalidRequest()
            throws Exception {
        mockMvc.perform(get("/api/v1/test/social/required-query")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void sensitiveResponseUsesNoStoreConvention() throws Exception {
        mockMvc.perform(get("/api/v1/test/social/cache").with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"));
    }

    @Test
    void accessDeniedRemainsSpringSecurity403() throws Exception {
        mockMvc.perform(get("/api/v1/test/social/denied").with(actorJwt()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
    }

    private void assertInvalidBody(String body) throws Exception {
        mockMvc.perform(post("/api/v1/test/social/strict")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message")
                        .value("The request is invalid."));
    }

    private org.springframework.test.web.servlet.request.RequestPostProcessor
            actorJwt() {
        return jwt().jwt(builder -> builder.subject(ACTOR_ID.toString()));
    }

    @SocialApiController
    @RequestMapping("/api/v1/test/social")
    static class TestController {

        private final AuthenticatedActorResolver actorResolver;
        private final PublicPaginationValidator paginationValidator;

        TestController(
                AuthenticatedActorResolver actorResolver,
                PublicPaginationValidator paginationValidator
        ) {
            this.actorResolver = actorResolver;
            this.paginationValidator = paginationValidator;
        }

        @GetMapping("/actor")
        Map<String, UUID> actor(@AuthenticationPrincipal Jwt jwt) {
            return Map.of("actorId", actorResolver.requireExistingActor(jwt));
        }

        @PostMapping(
                path = "/strict",
                consumes = MediaType.APPLICATION_JSON_VALUE
        )
        Map<String, String> strict(@Valid @RequestBody StrictRequest request) {
            return Map.of("status", request.visibility().name());
        }

        @GetMapping("/uuid/{id}")
        Map<String, UUID> uuid(@PathVariable UUID id) {
            return Map.of("id", id);
        }

        @GetMapping("/page")
        Map<String, Long> page(
                @RequestParam(required = false) Integer page,
                @RequestParam(required = false) Integer size,
                @RequestParam(required = false) String sort
        ) {
            return Map.of(
                    "offset",
                    paginationValidator.create(page, size, sort).getOffset()
            );
        }

        @GetMapping("/required-query")
        Map<String, String> requiredQuery(@RequestParam String query) {
            return Map.of("query", query);
        }

        @GetMapping("/cache")
        org.springframework.http.ResponseEntity<Map<String, String>> cache() {
            return SocialHttpResponses.noStore(Map.of("status", "ok"));
        }

        @GetMapping("/ineligible")
        void ineligible() {
            throw new UserDiscoveryException(
                    UserDiscoveryFailureReason.ACTOR_NOT_ELIGIBLE
            );
        }

        @GetMapping("/denied")
        void denied() {
            throw new AccessDeniedException("denied");
        }
    }

    record StrictRequest(
            @JsonDeserialize(using = StrictStringDeserializer.class)
            @NotBlank String name,
            @JsonDeserialize(using = StrictUuidDeserializer.class)
            @NotNull UUID targetId,
            @JsonDeserialize(using = StrictVisibilityDeserializer.class)
            @NotNull FriendListVisibility visibility
    ) implements StrictJsonRequest {
    }

    static class StrictVisibilityDeserializer
            extends ValueDeserializer<FriendListVisibility> {

        @Override
        public FriendListVisibility deserialize(
                JsonParser parser,
                DeserializationContext context
        ) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(
                        FriendListVisibility.class,
                        "Expected a visibility JSON string"
                );
            }
            try {
                return FriendListVisibility.valueOf(parser.getString());
            } catch (IllegalArgumentException exception) {
                return context.reportInputMismatch(
                        FriendListVisibility.class,
                        "Expected a supported visibility value"
                );
            }
        }
    }
}
