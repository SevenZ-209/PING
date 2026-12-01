package com.ping.backend.repository;

import com.ping.backend.entity.UserProfile;

public interface UserProfileCommands {

    void persist(UserProfile profile);
}
