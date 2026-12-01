package com.ping.backend.repository;

import com.ping.backend.entity.Friendship;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface FriendshipRepository
        extends JpaRepository<Friendship, UUID>,
        FriendshipCommands,
        FriendshipQueries {
}
