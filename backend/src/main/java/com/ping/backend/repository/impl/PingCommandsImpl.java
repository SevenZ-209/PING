package com.ping.backend.repository.impl;

import com.ping.backend.entity.Ping;
import com.ping.backend.repository.PingCommands;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
public class PingCommandsImpl implements PingCommands {

    private final EntityManager entityManager;
    private final PostgresPingLockSupport lockSupport;

    public PingCommandsImpl(
            EntityManager entityManager,
            PostgresPingLockSupport lockSupport
    ) {
        this.entityManager = entityManager;
        this.lockSupport = lockSupport;
    }

    @Override
    public void persist(Ping ping) {
        Objects.requireNonNull(ping, "ping is required");
        entityManager.persist(ping);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Ping> findByIdForUpdate(UUID pingId) {
        Objects.requireNonNull(pingId, "pingId is required");

        boolean existsAndLocked = lockSupport.executeWithLockTimeout(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id FROM pings WHERE id = ? FOR UPDATE"
            )) {
                statement.setObject(1, pingId);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        });

        if (!existsAndLocked) {
            return Optional.empty();
        }

        return Optional.ofNullable(entityManager.find(Ping.class, pingId));
    }
}
