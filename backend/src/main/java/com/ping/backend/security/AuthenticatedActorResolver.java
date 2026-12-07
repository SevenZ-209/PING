package com.ping.backend.security;

import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.repository.UserRepository;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class AuthenticatedActorResolver {

    private final UserRepository userRepository;

    public AuthenticatedActorResolver(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public UUID requireExistingActor(Jwt jwt) {
        UUID actorId = actorId(jwt);
        if (!userRepository.existsById(actorId)) {
            throw new CurrentUserNotFoundException();
        }
        return actorId;
    }

    public boolean accountExists(Jwt jwt) {
        return userRepository.existsById(actorId(jwt));
    }

    private UUID actorId(Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null) {
            throw new CurrentUserNotFoundException();
        }

        try {
            UUID actorId = UUID.fromString(jwt.getSubject());
            if (!actorId.toString().equalsIgnoreCase(jwt.getSubject())) {
                throw new CurrentUserNotFoundException();
            }
            return actorId;
        } catch (IllegalArgumentException exception) {
            throw new CurrentUserNotFoundException();
        }
    }
}
