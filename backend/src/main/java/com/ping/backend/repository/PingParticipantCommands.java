package com.ping.backend.repository;

import com.ping.backend.entity.PingParticipant;

import java.util.Optional;
import java.util.UUID;

public interface PingParticipantCommands {

    void persist(PingParticipant participant);

    Optional<PingParticipant> findManagedByPingIdAndUserId(
            UUID pingId,
            UUID userId
    );
}
