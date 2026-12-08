package com.ping.backend.repository;

import com.ping.backend.entity.PingRecipient;

import java.util.Collection;

public interface PingRecipientCommands {

    void persist(PingRecipient recipient);

    void persistAll(Collection<PingRecipient> recipients);
}
