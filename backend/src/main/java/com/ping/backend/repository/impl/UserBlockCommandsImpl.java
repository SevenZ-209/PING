package com.ping.backend.repository.impl;

import com.ping.backend.entity.UserBlock;
import com.ping.backend.repository.UserBlockCommands;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Objects;

@Repository
public class UserBlockCommandsImpl implements UserBlockCommands {

    private final EntityManager entityManager;

    public UserBlockCommandsImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void persist(UserBlock block) {
        Objects.requireNonNull(block, "block is required");
        entityManager.persist(block);
    }
}
