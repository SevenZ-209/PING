package com.ping.backend.dto.user;

import java.util.UUID;

public record CurrentUserResponse(
        UUID id,
        String email,
        String displayName,
        boolean emailVerified
) {
}
