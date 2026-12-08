package com.ping.backend.repository;

import com.ping.backend.entity.Ping;

import java.util.Optional;
import java.util.UUID;

public interface PingCommands {

    void persist(Ping ping);

    Optional<Ping> findByIdForUpdate(UUID pingId);
}
