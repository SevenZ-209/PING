package com.ping.backend.repository.impl;

import com.ping.backend.entity.FriendRequest;
import com.ping.backend.repository.FriendRequestCommands;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Objects;

@Repository
public class FriendRequestCommandsImpl implements FriendRequestCommands {

    private final EntityManager entityManager;

    public FriendRequestCommandsImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void persist(FriendRequest request) {
        Objects.requireNonNull(request, "request is required");
        entityManager.persist(request);
    }
}
