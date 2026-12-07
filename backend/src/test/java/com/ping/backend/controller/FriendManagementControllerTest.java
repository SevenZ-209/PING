package com.ping.backend.controller;

import com.ping.backend.config.SecurityConfig;
import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.exception.SocialApiExceptionHandler;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.security.AuthenticatedActorResolver;
import com.ping.backend.security.RestAccessDeniedHandler;
import com.ping.backend.security.RestAuthenticationEntryPoint;
import com.ping.backend.service.FriendManagementQueryService;
import com.ping.backend.service.FriendManagementService;
import com.ping.backend.service.model.BlockedUserSummary;
import com.ping.backend.service.model.FriendSummary;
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
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = FriendManagementController.class)
@Import({
        SecurityConfig.class,
        RestAuthenticationEntryPoint.class,
        RestAccessDeniedHandler.class,
        AuthenticatedActorResolver.class,
        SocialApiExceptionHandler.class,
        PublicPaginationValidator.class
})
class FriendManagementControllerTest {

    private static final String BASE_URL = "/api/v1/users";
    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );
    private static final UUID TARGET_ID = UUID.fromString(
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    );
    private static final UUID SECOND_ID = UUID.fromString(
            "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
    );

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private FriendManagementQueryService queryService;

    @MockitoBean
    private FriendManagementService managementService;

    @BeforeEach
    void accountExists() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    @Test
    void allSevenEndpointsRequireAuthentication() throws Exception {
        mockMvc.perform(get(BASE_URL + "/me/friends"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(BASE_URL + "/{userId}/friends", TARGET_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete(BASE_URL + "/me/friends/{userId}", TARGET_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(BASE_URL + "/me/blocked-users"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(put(BASE_URL + "/me/blocked-users/{userId}", TARGET_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete(
                        BASE_URL + "/me/blocked-users/{userId}",
                        TARGET_ID
                ))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(patch(BASE_URL + "/me/friend-list-visibility")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visibility\":\"PUBLIC\"}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(queryService, managementService);
    }

    @Test
    void deletedActorReturns401BeforeServiceCall() throws Exception {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        mockMvc.perform(get(BASE_URL + "/me/friends").with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mockMvc.perform(put(BASE_URL + "/me/blocked-users/{userId}", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        verifyNoInteractions(queryService, managementService);
    }

    @Test
    void ownFriendsRoutePrecedenceDefaultPaginationAndAllowlist()
            throws Exception {
        PageRequest pageable = PageRequest.of(0, 20);
        when(queryService.getOwnFriends(ACTOR_ID, pageable)).thenReturn(
                new SliceImpl<>(
                        List.of(new FriendSummary(
                                TARGET_ID,
                                "minhanh",
                                "Minh Anh",
                                "avatars/private"
                        )),
                        pageable,
                        false
                )
        );

        mockMvc.perform(get(BASE_URL + "/me/friends")
                        .with(actorJwt())
                        .param("actorId", TARGET_ID.toString())
                        .param("viewerId", TARGET_ID.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.hasNext").value(false))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(TARGET_ID.toString()))
                .andExpect(jsonPath("$.items[0].username").value("minhanh"))
                .andExpect(jsonPath("$.items[0].displayName").value("Minh Anh"))
                .andExpect(jsonPath("$.items[0].avatarObjectKey")
                        .doesNotExist())
                .andExpect(jsonPath("$.items[0].email").doesNotExist());

        verify(queryService).getOwnFriends(ACTOR_ID, pageable);
        verify(queryService, never()).getFriendList(any(), any(), any());
    }

    @Test
    void thirdPartyFriendListPreservesCustomPaginationOrderingAndHasNext()
            throws Exception {
        PageRequest pageable = PageRequest.of(1, 2);
        when(queryService.getFriendList(ACTOR_ID, TARGET_ID, pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(
                                new FriendSummary(
                                        SECOND_ID,
                                        "second_user",
                                        "Second User",
                                        null
                                ),
                                new FriendSummary(
                                        ACTOR_ID,
                                        "actor_user",
                                        "Actor User",
                                        "avatars/actor"
                                )
                        ),
                        pageable,
                        true
                ));

        mockMvc.perform(get(BASE_URL + "/{userId}/friends", TARGET_ID)
                        .with(actorJwt())
                        .param("page", "1")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.items[0].userId")
                        .value(SECOND_ID.toString()))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(ACTOR_ID.toString()))
                .andExpect(jsonPath("$.items[1].avatarObjectKey")
                        .doesNotExist());

        verify(queryService).getFriendList(ACTOR_ID, TARGET_ID, pageable);
    }

    @Test
    void blockedUsersListPreservesExplicitNullUsernameAndAllowlist()
            throws Exception {
        PageRequest pageable = PageRequest.of(0, 20);
        when(queryService.getOwnBlockedUsers(ACTOR_ID, pageable)).thenReturn(
                new SliceImpl<>(
                        List.of(
                                new BlockedUserSummary(
                                        TARGET_ID,
                                        "blocked_onboarded",
                                        "Blocked Onboarded",
                                        "avatars/blocked"
                                ),
                                new BlockedUserSummary(
                                        SECOND_ID,
                                        null,
                                        "Profileless Blocked",
                                        null
                                )
                        ),
                        pageable,
                        false
                )
        );

        mockMvc.perform(get(BASE_URL + "/me/blocked-users").with(actorJwt()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[0].username")
                        .value("blocked_onboarded"))
                .andExpect(jsonPath("$.items[0].avatarObjectKey")
                        .doesNotExist())
                .andExpect(jsonPath("$.items[1]", aMapWithSize(3)))
                .andExpect(jsonPath("$.items[1].userId")
                        .value(SECOND_ID.toString()))
                .andExpect(jsonPath("$.items[1].username")
                        .value((Object) null))
                .andExpect(jsonPath("$.items[1].displayName")
                        .value("Profileless Blocked"));

        verify(queryService).getOwnBlockedUsers(ACTOR_ID, pageable);
    }

    @Test
    void listEndpointsRejectInvalidPaginationAndCallerSort() throws Exception {
        for (String url : List.of(
                BASE_URL + "/me/friends",
                BASE_URL + "/" + TARGET_ID + "/friends",
                BASE_URL + "/me/blocked-users"
        )) {
            mockMvc.perform(get(url).with(actorJwt()).param("page", "-1"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(url).with(actorJwt()).param("size", "51"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(url)
                            .with(actorJwt())
                            .param("page", "201")
                            .param("size", "50"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(url)
                            .with(actorJwt())
                            .param("sort", "username,asc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(url).with(actorJwt()).param("sort", ""))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PAGINATION"));
            mockMvc.perform(get(url).with(actorJwt()).param("page", "abc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }

        verifyNoInteractions(queryService);
    }

    @Test
    void unfriendBlockAndUnblockDelegateAndReturnEmptyNoStore204()
            throws Exception {
        mockMvc.perform(delete(BASE_URL + "/me/friends/{userId}", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        mockMvc.perform(put(BASE_URL + "/me/blocked-users/{userId}", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        mockMvc.perform(delete(
                        BASE_URL + "/me/blocked-users/{userId}",
                        TARGET_ID
                ).with(actorJwt()))
                .andExpect(status().isNoContent())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(content().string(""));

        verify(managementService).unfriend(ACTOR_ID, TARGET_ID);
        verify(managementService).block(ACTOR_ID, TARGET_ID);
        verify(managementService).unblock(ACTOR_ID, TARGET_ID);
    }

    @Test
    void visibilityUpdateAcceptsApprovedEnumsAndReturnsEmptyNoStore204()
            throws Exception {
        for (FriendListVisibility visibility : FriendListVisibility.values()) {
            mockMvc.perform(patch(BASE_URL + "/me/friend-list-visibility")
                            .with(actorJwt())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"visibility\":\"" + visibility.name()
                                    + "\"}"))
                    .andExpect(status().isNoContent())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(header().string("Pragma", "no-cache"))
                    .andExpect(content().string(""));

            verify(managementService).updateFriendListVisibility(
                    ACTOR_ID,
                    visibility
            );
        }
    }

    @Test
    void visibilityUpdateRejectsInvalidEnumJsonTokensAndUnknownFields()
            throws Exception {
        assertInvalidVisibility("{}");
        assertInvalidVisibility("{\"visibility\":null}");
        assertInvalidVisibility("{\"visibility\":0}");
        assertInvalidVisibility("{\"visibility\":1}");
        assertInvalidVisibility("{\"visibility\":true}");
        assertInvalidVisibility("{\"visibility\":{}}");
        assertInvalidVisibility("{\"visibility\":[]}");
        assertInvalidVisibility("{\"visibility\":\"public\"}");
        assertInvalidVisibility("{\"visibility\":\" PUBLIC \"}");
        assertInvalidVisibility("{\"visibility\":\"UNKNOWN\"}");
        assertInvalidVisibility("{\"visibility\":\"\"}");
        assertInvalidVisibility(
                "{\"visibility\":\"PUBLIC\",\"actorId\":\"" + TARGET_ID + "\"}"
        );
        assertInvalidVisibility(
                "{\"visibility\":\"PUBLIC\",\"viewerId\":\"" + TARGET_ID + "\"}"
        );
        assertInvalidVisibility(
                "{\"visibility\":\"PUBLIC\",\"extra\":\"field\"}"
        );
        assertInvalidVisibility("{\"visibility\":");

        mockMvc.perform(patch(BASE_URL + "/me/friend-list-visibility")
                        .with(actorJwt())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        verifyNoInteractions(managementService);
    }

    @Test
    void visibilityUnsupportedContentTypeRetainsHttp415Boundary()
            throws Exception {
        mockMvc.perform(patch(BASE_URL + "/me/friend-list-visibility")
                        .with(actorJwt())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("PUBLIC"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().string("Accept", "application/json"));

        verifyNoInteractions(managementService);
    }

    @Test
    void malformedPathUuidsReturnInvalidRequest() throws Exception {
        mockMvc.perform(get(BASE_URL + "/not-a-uuid/friends").with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(delete(BASE_URL + "/me/friends/not-a-uuid")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(put(BASE_URL + "/me/blocked-users/not-a-uuid")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(delete(BASE_URL + "/me/blocked-users/not-a-uuid")
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        verifyNoInteractions(queryService, managementService);
    }

    @Test
    void approvedBusinessExceptionsUseExpectedHttpMappings()
            throws Exception {
        doThrow(new FriendManagementException(
                FriendManagementFailureReason.SELF_TARGET
        )).when(managementService).block(ACTOR_ID, ACTOR_ID);
        mockMvc.perform(put(BASE_URL + "/me/blocked-users/{userId}", ACTOR_ID)
                        .with(actorJwt()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SELF_TARGET"));

        when(queryService.getOwnFriends(ACTOR_ID, PageRequest.of(0, 20)))
                .thenThrow(new FriendManagementException(
                        FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
                ));
        mockMvc.perform(get(BASE_URL + "/me/friends").with(actorJwt()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACTOR_NOT_ELIGIBLE"));

        doThrow(new FriendManagementException(
                FriendManagementFailureReason.TARGET_UNAVAILABLE
        )).when(managementService).block(ACTOR_ID, TARGET_ID);
        mockMvc.perform(put(BASE_URL + "/me/blocked-users/{userId}", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TARGET_UNAVAILABLE"));

        when(queryService.getFriendList(
                ACTOR_ID,
                TARGET_ID,
                PageRequest.of(0, 20)
        )).thenThrow(new FriendManagementException(
                FriendManagementFailureReason.FRIEND_LIST_NOT_ACCESSIBLE
        ));
        mockMvc.perform(get(BASE_URL + "/{userId}/friends", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code")
                        .value("FRIEND_LIST_NOT_ACCESSIBLE"));

        doThrow(new RelationshipLockContentionException(
                new SQLException("timeout", "55P03")
        )).when(managementService).unfriend(ACTOR_ID, TARGET_ID);
        mockMvc.perform(delete(BASE_URL + "/me/friends/{userId}", TARGET_ID)
                        .with(actorJwt()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RELATIONSHIP_BUSY"))
                .andExpect(jsonPath("$.message").value(
                        "The relationship is temporarily busy. "
                                + "Please try again."
                ));
    }

    private void assertInvalidVisibility(String body) throws Exception {
        mockMvc.perform(patch(BASE_URL + "/me/friend-list-visibility")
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
