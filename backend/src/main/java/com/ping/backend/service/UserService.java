package com.ping.backend.service;

import com.ping.backend.dto.user.CurrentUserResponse;
import com.ping.backend.entity.User;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class UserService {

    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Transactional(readOnly = true)
    public CurrentUserResponse getCurrentUser(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(CurrentUserNotFoundException::new);

        return new CurrentUserResponse(
                user.getId(),
                user.getEmail(),
                user.getDisplayName(),
                user.getEmailVerifiedAt() != null
        );
    }
}
