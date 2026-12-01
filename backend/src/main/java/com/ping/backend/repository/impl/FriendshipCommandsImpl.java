package com.ping.backend.repository.impl;

import com.ping.backend.entity.Friendship;
import com.ping.backend.repository.FriendshipCommands;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Objects;

@Repository
public class FriendshipCommandsImpl implements FriendshipCommands {

    private final EntityManager entityManager;

    public FriendshipCommandsImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void persist(Friendship friendship) {
        Objects.requireNonNull(friendship, "friendship is required");
        entityManager.persist(friendship);
    }
}
