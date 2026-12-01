package com.ping.backend.repository;

import com.ping.backend.entity.UserBlock;

public interface UserBlockCommands {

    void persist(UserBlock block);
}
