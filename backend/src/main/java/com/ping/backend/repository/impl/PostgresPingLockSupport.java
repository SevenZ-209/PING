package com.ping.backend.repository.impl;

import com.ping.backend.repository.PingLockContentionException;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

@Component
class PostgresPingLockSupport {

    private static final String LOCK_TIMEOUT = "3s";
    private static final String LOCK_NOT_AVAILABLE_SQL_STATE = "55P03";

    private final EntityManager entityManager;

    PostgresPingLockSupport(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    <T> T executeWithLockTimeout(SqlConnectionCallback<T> callback) {
        Objects.requireNonNull(callback, "callback is required");

        return entityManager.unwrap(Session.class)
                .doReturningWork(connection -> runWithScopedTimeout(connection, callback));
    }

    private <T> T runWithScopedTimeout(
            Connection connection,
            SqlConnectionCallback<T> callback
    ) throws SQLException {
        String previousLockTimeout = readLockTimeout(connection);
        setLocalLockTimeout(connection, LOCK_TIMEOUT);

        T result;
        try {
            result = callback.execute(connection);
        } catch (SQLException exception) {
            if (LOCK_NOT_AVAILABLE_SQL_STATE.equals(exception.getSQLState())) {
                throw new PingLockContentionException(exception);
            }
            throw exception;
        }

        setLocalLockTimeout(connection, previousLockTimeout);
        return result;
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

    @FunctionalInterface
    interface SqlConnectionCallback<T> {
        T execute(Connection connection) throws SQLException;
    }
}
