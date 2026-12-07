package com.ping.backend.exception;

import com.ping.backend.dto.ApiErrorResponse;
import com.ping.backend.security.AuthenticatedActorResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SocialApiExceptionHandlerTest {

    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );

    private final AuthenticatedActorResolver actorResolver =
            mock(AuthenticatedActorResolver.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<AuthenticatedActorResolver> actorProvider =
            mock(ObjectProvider.class);
    private final SocialApiExceptionHandler handler =
            new SocialApiExceptionHandler(actorProvider);
    private Jwt jwt;

    @BeforeEach
    void setUpAuthentication() {
        Instant now = Instant.parse("2026-12-06T00:00:00Z");
        jwt = Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject(ACTOR_ID.toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(300))
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt)
        );
        when(actorProvider.getIfAvailable()).thenReturn(actorResolver);
        when(actorResolver.accountExists(jwt)).thenReturn(true);
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @EnumSource(SocialOnboardingFailureReason.class)
    void onboardingReasonsHaveApprovedMappings(
            SocialOnboardingFailureReason reason
    ) {
        ResponseEntity<ApiErrorResponse> response =
                handler.handleSocialOnboarding(
                        new SocialOnboardingException(reason)
                );

        assertMapping(response, status(reason), reason.name());
    }

    @ParameterizedTest
    @EnumSource(SocialProfileFailureReason.class)
    void profileReasonsHaveApprovedMappings(SocialProfileFailureReason reason) {
        ResponseEntity<ApiErrorResponse> response =
                handler.handleSocialProfile(new SocialProfileException(reason));

        assertMapping(response, status(reason), reason.name());
    }

    @ParameterizedTest
    @EnumSource(UserSearchInputFailureReason.class)
    void searchInputReasonsHaveApprovedMappings(
            UserSearchInputFailureReason reason
    ) {
        ResponseEntity<ApiErrorResponse> response =
                handler.handleUserSearchInput(
                        new UserSearchInputException(reason)
                );

        assertMapping(response, HttpStatus.BAD_REQUEST, reason.name());
    }

    @ParameterizedTest
    @EnumSource(UserDiscoveryFailureReason.class)
    void discoveryReasonsHaveApprovedMappings(
            UserDiscoveryFailureReason reason
    ) {
        ResponseEntity<ApiErrorResponse> response =
                handler.handleUserDiscovery(new UserDiscoveryException(reason));

        assertMapping(response, HttpStatus.FORBIDDEN, reason.name());
    }

    @ParameterizedTest
    @EnumSource(FriendRequestFailureReason.class)
    void friendRequestReasonsHaveApprovedMappings(
            FriendRequestFailureReason reason
    ) {
        ResponseEntity<ApiErrorResponse> response =
                handler.handleFriendRequest(new FriendRequestException(reason));

        assertMapping(response, status(reason), reason.name());
    }

    @ParameterizedTest
    @EnumSource(FriendManagementFailureReason.class)
    void friendManagementReasonsHaveApprovedMappings(
            FriendManagementFailureReason reason
    ) {
        ResponseEntity<ApiErrorResponse> response =
                handler.handleFriendManagement(
                        new FriendManagementException(reason)
                );

        assertMapping(response, status(reason), reason.name());
    }

    @Test
    void actorNotEligible_deletedAccountReturnsExistingUnauthorizedContract() {
        when(actorResolver.accountExists(jwt)).thenReturn(false);

        ResponseEntity<ApiErrorResponse> response =
                handler.handleUserDiscovery(new UserDiscoveryException(
                        UserDiscoveryFailureReason.ACTOR_NOT_ELIGIBLE
                ));

        assertMapping(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        assertThat(response.getHeaders().getFirst("WWW-Authenticate"))
                .isEqualTo("Bearer");
        assertThat(response.getBody().message())
                .isEqualTo("Authentication is required");
    }

    @Test
    void actorNotEligible_missingPrincipalReturnsUnauthorized() {
        SecurityContextHolder.clearContext();

        ResponseEntity<ApiErrorResponse> response =
                handler.handleUserDiscovery(new UserDiscoveryException(
                        UserDiscoveryFailureReason.ACTOR_NOT_ELIGIBLE
                ));

        assertMapping(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
    }

    @Test
    void actorEligibilityRecheckFailureIsSanitizedInternalError() {
        when(actorResolver.accountExists(jwt)).thenThrow(
                new DataAccessResourceFailureException(
                        "synthetic persistence failure"
                )
        );

        ResponseEntity<ApiErrorResponse> response =
                handler.handleUserDiscovery(new UserDiscoveryException(
                        UserDiscoveryFailureReason.ACTOR_NOT_ELIGIBLE
                ));

        assertMapping(response, HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR");
        assertThat(response.getBody().message())
                .doesNotContain("persistence", "synthetic");
    }

    @Test
    void relationshipContentionReturnsApprovedRetryableConflict() {
        ResponseEntity<ApiErrorResponse> response =
                handler.handleRelationshipContention();

        assertMapping(response, HttpStatus.CONFLICT, "RELATIONSHIP_BUSY");
        assertThat(response.getBody().message()).isEqualTo(
                "The relationship is temporarily busy. Please try again."
        );
    }

    @Test
    void unexpectedFailureReturnsFixedSanitizedResponse() throws Exception {
        ResponseEntity<ApiErrorResponse> response = handler.handleUnexpected(
                new IllegalStateException(
                        "synthetic internal failure"
                )
        );

        assertMapping(response, HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR");
        assertThat(response.getBody().message())
                .isEqualTo("An unexpected error occurred.")
                .doesNotContain("synthetic", "failure");
    }

    private HttpStatus status(SocialOnboardingFailureReason reason) {
        return switch (reason) {
            case ACTOR_NOT_ELIGIBLE -> HttpStatus.FORBIDDEN;
            case INVALID_USERNAME, USERNAME_RESERVED -> HttpStatus.BAD_REQUEST;
            case USERNAME_TAKEN, ALREADY_ONBOARDED -> HttpStatus.CONFLICT;
        };
    }

    private HttpStatus status(SocialProfileFailureReason reason) {
        return switch (reason) {
            case ACTOR_NOT_ELIGIBLE -> HttpStatus.FORBIDDEN;
            case PROFILE_NOT_ACCESSIBLE -> HttpStatus.NOT_FOUND;
            case INVALID_DISPLAY_NAME, INVALID_BIO -> HttpStatus.BAD_REQUEST;
        };
    }

    private HttpStatus status(FriendRequestFailureReason reason) {
        return switch (reason) {
            case SELF_REQUEST -> HttpStatus.BAD_REQUEST;
            case ACTOR_NOT_ELIGIBLE -> HttpStatus.FORBIDDEN;
            case TARGET_UNAVAILABLE, REQUEST_NOT_ACCESSIBLE ->
                    HttpStatus.NOT_FOUND;
            case ALREADY_FRIENDS, PENDING_REQUEST_EXISTS,
                    DECLINE_COOLDOWN_ACTIVE, REQUEST_NOT_PENDING ->
                    HttpStatus.CONFLICT;
        };
    }

    private HttpStatus status(FriendManagementFailureReason reason) {
        return switch (reason) {
            case SELF_TARGET -> HttpStatus.BAD_REQUEST;
            case ACTOR_NOT_ELIGIBLE -> HttpStatus.FORBIDDEN;
            case TARGET_UNAVAILABLE, FRIEND_LIST_NOT_ACCESSIBLE ->
                    HttpStatus.NOT_FOUND;
        };
    }

    private void assertMapping(
            ResponseEntity<ApiErrorResponse> response,
            HttpStatus expectedStatus,
            String expectedCode
    ) {
        assertThat(response.getStatusCode()).isEqualTo(expectedStatus);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo(expectedCode);
    }
}
