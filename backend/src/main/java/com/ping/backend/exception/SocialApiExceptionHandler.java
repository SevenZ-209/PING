package com.ping.backend.exception;

import com.ping.backend.controller.SocialApiController;
import com.ping.backend.dto.ApiErrorResponse;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.security.AuthenticatedActorResolver;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(annotations = SocialApiController.class)
public class SocialApiExceptionHandler {

    private static final Logger log =
            LoggerFactory.getLogger(SocialApiExceptionHandler.class);

    private final ObjectProvider<AuthenticatedActorResolver> actorResolver;

    public SocialApiExceptionHandler(
            ObjectProvider<AuthenticatedActorResolver> actorResolver
    ) {
        this.actorResolver = actorResolver;
    }

    @ExceptionHandler(SocialOnboardingException.class)
    public ResponseEntity<ApiErrorResponse> handleSocialOnboarding(
            SocialOnboardingException exception
    ) {
        return switch (exception.getReason()) {
            case ACTOR_NOT_ELIGIBLE -> actorNotEligible();
            case INVALID_USERNAME -> error(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_USERNAME",
                    "The username is invalid."
            );
            case USERNAME_RESERVED -> error(
                    HttpStatus.BAD_REQUEST,
                    "USERNAME_RESERVED",
                    "The username is not available."
            );
            case USERNAME_TAKEN -> error(
                    HttpStatus.CONFLICT,
                    "USERNAME_TAKEN",
                    "The username is already taken."
            );
            case ALREADY_ONBOARDED -> error(
                    HttpStatus.CONFLICT,
                    "ALREADY_ONBOARDED",
                    "Social onboarding has already been completed."
            );
        };
    }

    @ExceptionHandler(SocialProfileException.class)
    public ResponseEntity<ApiErrorResponse> handleSocialProfile(
            SocialProfileException exception
    ) {
        return switch (exception.getReason()) {
            case ACTOR_NOT_ELIGIBLE -> actorNotEligible();
            case PROFILE_NOT_ACCESSIBLE -> inaccessible(
                    "PROFILE_NOT_ACCESSIBLE",
                    "The profile is not accessible."
            );
            case INVALID_DISPLAY_NAME -> invalid(
                    "INVALID_DISPLAY_NAME",
                    "The display name is invalid."
            );
            case INVALID_BIO -> invalid(
                    "INVALID_BIO",
                    "The bio is invalid."
            );
        };
    }

    @ExceptionHandler(UserSearchInputException.class)
    public ResponseEntity<ApiErrorResponse> handleUserSearchInput(
            UserSearchInputException exception
    ) {
        return switch (exception.getReason()) {
            case QUERY_TOO_LONG -> invalid(
                    "QUERY_TOO_LONG",
                    "The search query is too long."
            );
            case INVALID_USERNAME_SEARCH -> invalid(
                    "INVALID_USERNAME_SEARCH",
                    "The username search is invalid."
            );
        };
    }

    @ExceptionHandler(UserDiscoveryException.class)
    public ResponseEntity<ApiErrorResponse> handleUserDiscovery(
            UserDiscoveryException exception
    ) {
        return switch (exception.getReason()) {
            case ACTOR_NOT_ELIGIBLE -> actorNotEligible();
        };
    }

    @ExceptionHandler(FriendRequestException.class)
    public ResponseEntity<ApiErrorResponse> handleFriendRequest(
            FriendRequestException exception
    ) {
        return switch (exception.getReason()) {
            case SELF_REQUEST -> invalid(
                    "SELF_REQUEST",
                    "A friend request cannot target the authenticated user."
            );
            case ACTOR_NOT_ELIGIBLE -> actorNotEligible();
            case TARGET_UNAVAILABLE -> inaccessible(
                    "TARGET_UNAVAILABLE",
                    "The target is not available."
            );
            case ALREADY_FRIENDS -> conflict(
                    "ALREADY_FRIENDS",
                    "The users are already friends."
            );
            case PENDING_REQUEST_EXISTS -> conflict(
                    "PENDING_REQUEST_EXISTS",
                    "A pending friend request already exists."
            );
            case DECLINE_COOLDOWN_ACTIVE -> conflict(
                    "DECLINE_COOLDOWN_ACTIVE",
                    "A new friend request cannot be sent yet."
            );
            case REQUEST_NOT_ACCESSIBLE -> inaccessible(
                    "REQUEST_NOT_ACCESSIBLE",
                    "The friend request is not accessible."
            );
            case REQUEST_NOT_PENDING -> conflict(
                    "REQUEST_NOT_PENDING",
                    "The friend request is no longer pending."
            );
        };
    }

    @ExceptionHandler(FriendManagementException.class)
    public ResponseEntity<ApiErrorResponse> handleFriendManagement(
            FriendManagementException exception
    ) {
        return switch (exception.getReason()) {
            case SELF_TARGET -> invalid(
                    "SELF_TARGET",
                    "The operation cannot target the authenticated user."
            );
            case ACTOR_NOT_ELIGIBLE -> actorNotEligible();
            case TARGET_UNAVAILABLE -> inaccessible(
                    "TARGET_UNAVAILABLE",
                    "The target is not available."
            );
            case FRIEND_LIST_NOT_ACCESSIBLE -> inaccessible(
                    "FRIEND_LIST_NOT_ACCESSIBLE",
                    "The friend list is not accessible."
            );
        };
    }

    @ExceptionHandler(RelationshipLockContentionException.class)
    public ResponseEntity<ApiErrorResponse> handleRelationshipContention() {
        return conflict(
                "RELATIONSHIP_BUSY",
                "The relationship is temporarily busy. Please try again."
        );
    }

    @ExceptionHandler(PingException.class)
    public ResponseEntity<ApiErrorResponse> handlePing(PingException exception) {
        return switch (exception.getReason()) {
            case ACTOR_NOT_ELIGIBLE -> noStoreError(actorNotEligible());
            case PING_NOT_ACCESSIBLE -> noStoreError(inaccessible(
                    "PING_NOT_ACCESSIBLE",
                    "The ping is not accessible."
            ));
            case PING_RECIPIENTS_UNAVAILABLE -> noStoreError(inaccessible(
                    "PING_RECIPIENTS_UNAVAILABLE",
                    "One or more selected recipients are unavailable."
            ));
            case CREATOR_CANNOT_JOIN -> noStoreError(invalid(
                    "CREATOR_CANNOT_JOIN",
                    "The creator cannot join their own ping."
            ));
            case CREATOR_CANNOT_LEAVE -> noStoreError(invalid(
                    "CREATOR_CANNOT_LEAVE",
                    "The creator cannot leave their own ping."
            ));
            case PING_NOT_ACTIVE -> noStoreError(conflict(
                    "PING_NOT_ACTIVE",
                    "The ping is no longer active."
            ));
            case PING_FULL -> noStoreError(conflict(
                    "PING_FULL",
                    "The ping has reached maximum capacity."
            ));
            case INVALID_REQUEST -> noStoreError(invalid(
                    "INVALID_REQUEST",
                    "The request is invalid."
            ));
            case INVALID_PING_TITLE -> noStoreError(invalid(
                    "INVALID_PING_TITLE",
                    "The ping title is invalid."
            ));
            case INVALID_PING_LOCATION -> noStoreError(invalid(
                    "INVALID_PING_LOCATION",
                    "The ping location is invalid."
            ));
            case INVALID_PING_NOTE -> noStoreError(invalid(
                    "INVALID_PING_NOTE",
                    "The ping note is invalid."
            ));
            case INVALID_PING_DURATION -> noStoreError(invalid(
                    "INVALID_PING_DURATION",
                    "The ping duration is invalid."
            ));
            case INVALID_PING_SCHEDULE -> noStoreError(invalid(
                    "INVALID_PING_SCHEDULE",
                    "The ping schedule is invalid."
            ));
            case INVALID_PING_CAPACITY -> noStoreError(invalid(
                    "INVALID_PING_CAPACITY",
                    "The ping capacity is invalid."
            ));
            case INVALID_PING_RECIPIENTS -> noStoreError(invalid(
                    "INVALID_PING_RECIPIENTS",
                    "The ping recipients are invalid."
            ));
        };
    }

    @ExceptionHandler(PingLockContentionException.class)
    public ResponseEntity<ApiErrorResponse> handlePingLockContention() {
        return noStoreError(conflict(
                "PING_BUSY",
                "The ping is temporarily busy. Please try again."
        ));
    }

    @ExceptionHandler(InvalidPaginationException.class)
    public ResponseEntity<ApiErrorResponse> handleInvalidPagination() {
        return invalid(
                "INVALID_PAGINATION",
                "The pagination parameters are invalid."
        );
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class,
            MethodArgumentNotValidException.class,
            HandlerMethodValidationException.class,
            BindException.class,
            ConstraintViolationException.class
    })
    public ResponseEntity<ApiErrorResponse> handleInvalidRequest() {
        return invalid("INVALID_REQUEST", "The request is invalid.");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleUnsupportedMediaType() {
        return error(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "UNSUPPORTED_MEDIA_TYPE",
                "The request content type is not supported."
        );
    }

    @ExceptionHandler(CurrentUserNotFoundException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingActor() {
        return unauthorized();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(
            Exception exception
    ) throws Exception {
        if (exception instanceof AuthenticationException
                || exception instanceof AccessDeniedException) {
            throw exception;
        }
        return internalError(exception);
    }

    private ResponseEntity<ApiErrorResponse> actorNotEligible() {
        Authentication authentication = SecurityContextHolder.getContext()
                .getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            return unauthorized();
        }

        try {
            AuthenticatedActorResolver resolver = actorResolver.getIfAvailable();
            if (resolver == null) {
                return internalError(new IllegalStateException(
                        "Authenticated actor resolver is unavailable"
                ));
            }
            return resolver.accountExists(jwt)
                    ? error(
                            HttpStatus.FORBIDDEN,
                            "ACTOR_NOT_ELIGIBLE",
                            "The authenticated user is not eligible "
                                    + "for this operation."
                    )
                    : unauthorized();
        } catch (CurrentUserNotFoundException exception) {
            return unauthorized();
        } catch (RuntimeException exception) {
            return internalError(exception);
        }
    }

    private ResponseEntity<ApiErrorResponse> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(new ApiErrorResponse(
                        "UNAUTHORIZED",
                        "Authentication is required"
                ));
    }

    private ResponseEntity<ApiErrorResponse> invalid(
            String code,
            String message
    ) {
        return error(HttpStatus.BAD_REQUEST, code, message);
    }

    private ResponseEntity<ApiErrorResponse> inaccessible(
            String code,
            String message
    ) {
        return error(HttpStatus.NOT_FOUND, code, message);
    }

    private ResponseEntity<ApiErrorResponse> conflict(
            String code,
            String message
    ) {
        return error(HttpStatus.CONFLICT, code, message);
    }

    private ResponseEntity<ApiErrorResponse> internalError(
            Throwable exception
    ) {
        log.error("Unexpected social API failure", exception);
        return error(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "An unexpected error occurred."
        );
    }

    private ResponseEntity<ApiErrorResponse> noStoreError(
            ResponseEntity<ApiErrorResponse> response
    ) {
        return ResponseEntity.status(response.getStatusCode())
                .headers(response.getHeaders())
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .body(response.getBody());
    }

    private ResponseEntity<ApiErrorResponse> error(
            HttpStatus status,
            String code,
            String message
    ) {
        return ResponseEntity.status(status)
                .body(new ApiErrorResponse(code, message));
    }
}
