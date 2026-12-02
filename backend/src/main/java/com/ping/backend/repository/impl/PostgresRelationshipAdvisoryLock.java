package com.ping.backend.repository.impl;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.repository.RelationshipAdvisoryLock;
import com.ping.backend.service.RelationshipLockKeyGenerator;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

@Repository
public class PostgresRelationshipAdvisoryLock
        implements RelationshipAdvisoryLock {

    private static final String LOCK_TIMEOUT = "3s";

    private static final String LOCK_NOT_AVAILABLE_SQL_STATE = "55P03";

    private final EntityManager entityManager;

    private final RelationshipLockKeyGenerator lockKeyGenerator;

    public PostgresRelationshipAdvisoryLock(
            EntityManager entityManager,
            RelationshipLockKeyGenerator lockKeyGenerator
    ) {
        this.entityManager = entityManager;
        this.lockKeyGenerator = lockKeyGenerator;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void acquire(UserPair pair) {
        Objects.requireNonNull(pair, "pair is required");

        long lockKey = lockKeyGenerator.generate(pair);

        entityManager.unwrap(Session.class).doWork(
                connection -> acquire(connection, lockKey)
        );
    }

    private void acquire(Connection connection, long lockKey)
            throws SQLException {
        String previousLockTimeout = readLockTimeout(connection);

        setLocalLockTimeout(connection, LOCK_TIMEOUT);

        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_advisory_xact_lock(?)"
        )) {
            statement.setLong(1, lockKey);
            statement.execute();
        } catch (SQLException exception) {
            if (LOCK_NOT_AVAILABLE_SQL_STATE.equals(exception.getSQLState())) {
                throw new RelationshipLockContentionException(exception);
            }

            throw exception;
        }

        setLocalLockTimeout(connection, previousLockTimeout);
    }

    private String readLockTimeout(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SHOW lock_timeout")) {
            result.next();
            return result.getString(1);
        }
    }

    private void setLocalLockTimeout(
            Connection connection,
            String value
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT set_config('lock_timeout', ?, true)"
        )) {
            statement.setString(1, value);
            statement.execute();
        }
    }
}
