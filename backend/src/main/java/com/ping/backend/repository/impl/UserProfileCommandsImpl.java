package com.ping.backend.repository.impl;

import com.ping.backend.entity.UserProfile;
import com.ping.backend.repository.UserProfileCommands;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Objects;

@Repository
public class UserProfileCommandsImpl implements UserProfileCommands {

    private final EntityManager entityManager;

    public UserProfileCommandsImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void persist(UserProfile profile) {
        Objects.requireNonNull(profile, "profile is required");
        entityManager.persist(profile);
    }
}
