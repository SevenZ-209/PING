package com.ping.backend.repository;

import com.ping.backend.entity.Ping;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface PingRepository
        extends JpaRepository<Ping, UUID>,
        PingCommands,
        PingQueries {
}
