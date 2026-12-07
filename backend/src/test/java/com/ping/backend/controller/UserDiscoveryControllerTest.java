package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.service.UserDiscoveryService;
import com.ping.backend.service.model.DiscoveryResult;
import com.ping.backend.service.model.RelationshipContext;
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
import com.ping.backend.exception.UserDiscoveryException;
import com.ping.backend.exception.UserDiscoveryFailureReason;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = UserDiscoveryController.class)
@Import({
        SecurityConfig.class,
        RestAuthenticationEntryPoint.class,
        RestAccessDeniedHandler.class,
        AuthenticatedActorResolver.class,
        SocialApiExceptionHandler.class,
        PublicPaginationValidator.class
})
class UserDiscoveryControllerTest {

    private static final String URL = "/api/v1/users/search";

    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );

    private static final UUID TARGET_ID = UUID.fromString(
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    );

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private UserDiscoveryService discoveryService;

    @BeforeEach
    void accountExists() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    @Test
    void searchWithoutAuthenticationReturns401() throws Exception {
        mockMvc.perform(get(URL).param("q", "minh"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(discoveryService);
    }

    @Test
    void searchWithDefaultPaginationReturnsExactResponse()
            throws Exception {
        PageRequest pageable = PageRequest.of(0, 20);

        DiscoveryResult result = new DiscoveryResult(
                TARGET_ID,
                "minhanh",
                "Minh Anh",
                "private/avatar-key",
                RelationshipContext.FRIEND
        );

        when(discoveryService.searchUsers(ACTOR_ID, "minh", pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(result),
                        pageable,
                        false
                ));

        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(4)))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(TARGET_ID.toString()))
                .andExpect(jsonPath("$.items[0].username")
                        .value("minhanh"))
                .andExpect(jsonPath("$.items[0].displayName")
                        .value("Minh Anh"))
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("FRIEND"))
                .andExpect(jsonPath("$.items[0].avatarObjectKey")
                        .doesNotExist());

        verify(discoveryService).searchUsers(
                ACTOR_ID,
                "minh",
                pageable
        );
    }

    @Test
    void missingQueryReturns400() throws Exception {
        mockMvc.perform(get(URL).with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        verifyNoInteractions(discoveryService);
    }

    private RequestPostProcessor actorJwt() {
        return jwt().jwt(builder ->
                builder.subject(ACTOR_ID.toString())
        );
    }

    @Test
    void customPaginationPreservesMetadata() throws Exception {
        PageRequest pageable = PageRequest.of(2, 5);

        DiscoveryResult result = new DiscoveryResult(
                TARGET_ID,
                "minhanh",
                "Minh Anh",
                null,
                RelationshipContext.NONE
        );

        when(discoveryService.searchUsers(ACTOR_ID, "minh", pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(result),
                        pageable,
                        false
                ));

        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh")
                        .param("page", "2")
                        .param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.hasNext").value(false));

        verify(discoveryService).searchUsers(
                ACTOR_ID,
                "minh",
                pageable
        );
    }

    @Test
    void invalidPaginationReturns400() throws Exception {
        assertInvalidPagination("-1", "20");
        assertInvalidPagination("0", "0");
        assertInvalidPagination("0", "51");
        assertInvalidPagination("501", "20");
        assertInvalidPagination("2147483647", "50");

        verifyNoInteractions(discoveryService);
    }

    private void assertInvalidPagination(String page, String size)
            throws Exception {
        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh")
                        .param("page", page)
                        .param("size", size))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_PAGINATION"));
    }

    @Test
    void callerProvidedSortReturns400() throws Exception {
        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh")
                        .param("sort", "username,desc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_PAGINATION"));

        verifyNoInteractions(discoveryService);
    }
    @Test
    void malformedPaginationReturns400() throws Exception {
        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh")
                        .param("page", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_REQUEST"));

        verifyNoInteractions(discoveryService);
    }

    @Test
    void clientCannotOverrideAuthenticatedActor() throws Exception {
        PageRequest pageable = PageRequest.of(0, 20);

        when(discoveryService.searchUsers(ACTOR_ID, "minh", pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(),
                        pageable,
                        false
                ));

        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh")
                        .param("actorId", TARGET_ID.toString())
                        .param("viewerId", TARGET_ID.toString()))
                .andExpect(status().isOk());

        verify(discoveryService).searchUsers(
                ACTOR_ID,
                "minh",
                pageable
        );
    }
    @Test
    void deletedActorReturns401() throws Exception {
        when(userRepository.existsById(ACTOR_ID))
                .thenReturn(false);

        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code")
                        .value("UNAUTHORIZED"));

        verifyNoInteractions(discoveryService);
    }
    @Test
    void ineligibleActorReturns403() throws Exception {
        PageRequest pageable = PageRequest.of(0, 20);

        when(discoveryService.searchUsers(ACTOR_ID, "minh", pageable))
                .thenThrow(new UserDiscoveryException(
                        UserDiscoveryFailureReason.ACTOR_NOT_ELIGIBLE
                ));

        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code")
                        .value("ACTOR_NOT_ELIGIBLE"));
    }
    @Test
    void emptySearchReturnsEmptyItemsArray() throws Exception {
        PageRequest pageable = PageRequest.of(0, 20);

        when(discoveryService.searchUsers(ACTOR_ID, "x", pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(),
                        pageable,
                        false
                ));

        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "x"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false));
    }

    @Test
    void searchPreservesHasNextAndItemOrder() throws Exception {
        PageRequest pageable = PageRequest.of(0, 2);

        UUID secondId = UUID.randomUUID();

        DiscoveryResult first = new DiscoveryResult(
                TARGET_ID,
                "minhanh",
                "Minh Anh",
                null,
                RelationshipContext.OUTGOING_PENDING
        );

        DiscoveryResult second = new DiscoveryResult(
                secondId,
                "minhtuan",
                "Minh Tuan",
                null,
                RelationshipContext.INCOMING_PENDING
        );

        when(discoveryService.searchUsers(ACTOR_ID, "minh", pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(first, second),
                        pageable,
                        true
                ));

        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh")
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(TARGET_ID.toString()))
                .andExpect(jsonPath("$.items[0].relationshipContext")
                        .value("OUTGOING_PENDING"))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(secondId.toString()))
                .andExpect(jsonPath("$.items[1].relationshipContext")
                        .value("INCOMING_PENDING"));
    }

    @Test
    void emptySortParameterReturns400() throws Exception {
        mockMvc.perform(get(URL)
                        .with(actorJwt())
                        .param("q", "minh")
                        .param("sort", ""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code")
                        .value("INVALID_PAGINATION"));

        verifyNoInteractions(discoveryService);
    }
}