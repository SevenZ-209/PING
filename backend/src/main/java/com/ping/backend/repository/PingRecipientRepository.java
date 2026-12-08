package com.ping.backend.repository;

import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingRecipientId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PingRecipientRepository
        extends JpaRepository<PingRecipient, PingRecipientId>,
        PingRecipientCommands,
        PingRecipientQueries {
}
