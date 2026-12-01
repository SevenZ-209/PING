package com.ping.backend.repository;

import com.ping.backend.entity.UserBlock;
import com.ping.backend.entity.UserBlockId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserBlockRepository
        extends JpaRepository<UserBlock, UserBlockId>,
        UserBlockCommands,
        UserBlockQueries {
}
