package com.ping.backend.repository;

import com.ping.backend.entity.FriendRequest;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface FriendRequestRepository
        extends JpaRepository<FriendRequest, UUID>,
        FriendRequestCommands,
        FriendRequestQueries {
}
