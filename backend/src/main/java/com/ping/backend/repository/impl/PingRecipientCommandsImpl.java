package com.ping.backend.repository.impl;

import com.ping.backend.entity.PingRecipient;
import com.ping.backend.repository.PingRecipientCommands;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Objects;

@Repository
public class PingRecipientCommandsImpl implements PingRecipientCommands {

    private final EntityManager entityManager;

    public PingRecipientCommandsImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public void persist(PingRecipient recipient) {
        Objects.requireNonNull(recipient, "recipient is required");
        entityManager.persist(recipient);
    }

    @Override
    public void persistAll(Collection<PingRecipient> recipients) {
        Objects.requireNonNull(recipients, "recipients is required");
        for (PingRecipient recipient : recipients) {
            persist(recipient);
        }
    }
}
