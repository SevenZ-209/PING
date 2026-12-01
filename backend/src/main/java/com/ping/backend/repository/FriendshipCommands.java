package com.ping.backend.repository;

import com.ping.backend.entity.Friendship;

public interface FriendshipCommands {

    void persist(Friendship friendship);
}
