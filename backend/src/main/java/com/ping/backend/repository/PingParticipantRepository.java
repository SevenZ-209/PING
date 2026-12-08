package com.ping.backend.repository;

import com.ping.backend.entity.PingParticipant;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface PingParticipantRepository
        extends JpaRepository<PingParticipant, UUID>,
        PingParticipantCommands,
        PingParticipantQueries {
}
