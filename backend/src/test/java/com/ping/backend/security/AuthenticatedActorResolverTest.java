package com.ping.backend.security;

import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthenticatedActorResolverTest {

    private static final UUID ACTOR_ID = UUID.fromString(
            "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    );

    private final UserRepository userRepository = mock(UserRepository.class);
    private final AuthenticatedActorResolver resolver =
            new AuthenticatedActorResolver(userRepository);

    @Test
    void requireExistingActor_returnsValidatedJwtSubject() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);

        UUID result = resolver.requireExistingActor(jwt(ACTOR_ID.toString()));

        assertThat(result).isEqualTo(ACTOR_ID);
        verify(userRepository).existsById(ACTOR_ID);
    }

    @Test
    void requireExistingActor_missingAccount_returnsUnauthorizedFailure() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(false);

        assertThatThrownBy(() -> resolver.requireExistingActor(
                jwt(ACTOR_ID.toString())
        )).isInstanceOf(CurrentUserNotFoundException.class);
    }

    @Test
    void requireExistingActor_existingUnverifiedOrProfilelessAccountIsAccepted() {
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);

        assertThat(resolver.requireExistingActor(jwt(ACTOR_ID.toString())))
                .isEqualTo(ACTOR_ID);
    }

    @Test
    void requireExistingActor_usesOnlyJwtSubject() {
        UUID clientSuppliedId = UUID.fromString(
                "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        );
        when(userRepository.existsById(ACTOR_ID)).thenReturn(true);

        UUID result = resolver.requireExistingActor(jwt(ACTOR_ID.toString()));

        assertThat(result).isEqualTo(ACTOR_ID).isNotEqualTo(clientSuppliedId);
        verify(userRepository).existsById(ACTOR_ID);
    }

    @Test
    void requireExistingActor_invalidSubjectFailsClosed() {
        assertThatThrownBy(() -> resolver.requireExistingActor(jwt("invalid")))
                .isInstanceOf(CurrentUserNotFoundException.class);
    }

    @Test
    void requireExistingActor_missingPrincipalFailsClosed() {
        assertThatThrownBy(() -> resolver.requireExistingActor(null))
                .isInstanceOf(CurrentUserNotFoundException.class);
    }

    @Test
    void requireExistingActor_repositoryFailurePropagates() {
        DataAccessResourceFailureException failure =
                new DataAccessResourceFailureException("database unavailable");
        when(userRepository.existsById(ACTOR_ID)).thenThrow(failure);

        assertThatThrownBy(() -> resolver.requireExistingActor(
                jwt(ACTOR_ID.toString())
        )).isSameAs(failure);
    }

    private Jwt jwt(String subject) {
        Instant now = Instant.parse("2026-12-06T00:00:00Z");
        return Jwt.withTokenValue("test-token")
                .header("alg", "none")
                .subject(subject)
                .issuedAt(now)
                .expiresAt(now.plusSeconds(300))
                .build();
    }
}
