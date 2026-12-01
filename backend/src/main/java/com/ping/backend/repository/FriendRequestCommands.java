package com.ping.backend.repository;

import com.ping.backend.entity.FriendRequest;

public interface FriendRequestCommands {

    void persist(FriendRequest request);
}
