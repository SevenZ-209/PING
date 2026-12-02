package com.ping.backend.repository;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.RelationshipLockContentionException;
import com.ping.backend.service.RelationshipLockKeyGenerator;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class RelationshipAdvisoryLockIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final int WAIT_SECONDS = 10;

    private static final UUID FIRST = UUID.fromString(
            "00000000-0000-0000-0000-000000000001"
    );

    private static final UUID SECOND = UUID.fromString(
            "00000000-0000-0000-0000-000000000002"
    );

    private static final UUID THIRD = UUID.fromString(
            "00000000-0000-0000-0000-000000000006"
    );

    @Autowired
    private RelationshipAdvisoryLock advisoryLock;

    @Autowired
    private RelationshipLockKeyGenerator lockKeyGenerator;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private DataSource dataSource;

    private TransactionTemplate transactionTemplate;

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );
        transactionTemplate.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        transactionTemplate.setTimeout(15);

        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();

        try {
            assertThat(executor.awaitTermination(20, TimeUnit.SECONDS))
                    .isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Executor shutdown was interrupted", exception);
        }
    }

    @Test
    void componentIsWiredAndAcquiresPositiveAndNegativeSignedKeys() {
        assertThat(advisoryLock).isNotNull();
        assertThat(lockKeyGenerator).isNotNull();

        inTransaction(() -> {
            UserPair positivePair = UserPair.of(FIRST, SECOND);
            UserPair negativePair = UserPair.of(FIRST, THIRD);

            advisoryLock.acquire(positivePair);
            advisoryLock.acquire(negativePair);

            assertThat(currentTransactionHolds(
                    lockKeyGenerator.generate(positivePair)
            )).isTrue();
            assertThat(currentTransactionHolds(
                    lockKeyGenerator.generate(negativePair)
            )).isTrue();
        });
    }

    @Test
    void acquire_withoutTransactionIsRejected() {
        assertThatThrownBy(() ->
                advisoryLock.acquire(UserPair.of(FIRST, SECOND))
        ).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void reversedPairContendsOnSameKeyAndReleasesAfterCommit()
            throws Exception {
        UserPair forward = UserPair.of(FIRST, SECOND);
        UserPair reverse = UserPair.of(SECOND, FIRST);
        CountDownLatch holderAcquired = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        CountDownLatch waiterReady = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        AtomicInteger waiterPid = new AtomicInteger();

        Future<Void> holder = executor.submit(() -> {
            inTransaction(() -> {
                holderPid.set(currentBackendPid());
                advisoryLock.acquire(forward);
                holderAcquired.countDown();
                await(releaseHolder);
            });
            return null;
        });

        await(holderAcquired);

        Future<Void> waiter = executor.submit(() -> {
            inTransaction(() -> {
                waiterPid.set(currentBackendPid());
                waiterReady.countDown();
                advisoryLock.acquire(reverse);
            });
            return null;
        });

        try {
            await(waiterReady);
            awaitDatabaseBlocking(waiterPid.get(), holderPid.get());
        } finally {
            releaseHolder.countDown();
        }

        awaitFuture(holder);
        awaitFuture(waiter);

        assertThat(advisoryLocksHeldBy(holderPid.get())).isZero();
    }

    @Test
    void differentPairsProceedIndependently() throws Exception {
        UserPair heldPair = UserPair.of(FIRST, SECOND);
        UserPair independentPair = UserPair.of(FIRST, THIRD);
        CountDownLatch holderAcquired = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();

        Future<Void> holder = executor.submit(() -> {
            inTransaction(() -> {
                holderPid.set(currentBackendPid());
                advisoryLock.acquire(heldPair);
                holderAcquired.countDown();
                await(releaseHolder);
            });
            return null;
        });

        await(holderAcquired);

        try {
            Future<Void> independent = executor.submit(() -> {
                inTransaction(() -> advisoryLock.acquire(independentPair));
                return null;
            });

            awaitFuture(independent, 5);

            assertThat(holder.isDone()).isFalse();
            assertThat(advisoryLocksHeldBy(holderPid.get())).isEqualTo(1);
        } finally {
            releaseHolder.countDown();
        }

        awaitFuture(holder);
    }

    @Test
    void lockIsReleasedAfterRollback() {
        UserPair pair = UserPair.of(FIRST, SECOND);
        long key = lockKeyGenerator.generate(pair);
        AtomicInteger holderPid = new AtomicInteger();

        assertThatThrownBy(() -> inTransaction(() -> {
            holderPid.set(currentBackendPid());
            advisoryLock.acquire(pair);
            throw new TestRollbackException();
        })).isInstanceOf(TestRollbackException.class);

        assertThat(advisoryLocksHeldBy(holderPid.get())).isZero();
        assertThat(canAcquireInNewTransaction(key)).isTrue();
    }

    @Test
    void successfulAcquisitionRestoresPreviousTransactionLocalTimeout() {
        inTransaction(() -> {
            setLocalLockTimeout("9s");

            assertThat(currentLockTimeout()).isEqualTo("9s");

            advisoryLock.acquire(UserPair.of(FIRST, SECOND));

            assertThat(currentLockTimeout()).isEqualTo("9s");
        });
    }

    @Test
    void contentionTimesOutNearThreeSecondsAndDoesNotLeakState()
            throws Exception {
        UserPair pair = UserPair.of(FIRST, SECOND);
        CountDownLatch holderAcquired = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        AtomicInteger waiterPid = new AtomicInteger();

        Future<Void> holder = executor.submit(() -> {
            inTransaction(() -> {
                advisoryLock.acquire(pair);
                holderAcquired.countDown();
                await(releaseHolder);
            });
            return null;
        });

        await(holderAcquired);
        List<Connection> reservedConnections = reserveConnections(4);
        long startedAt = System.nanoTime();

        try {
            Throwable failure = catchFailure(() -> inTransaction(() -> {
                waiterPid.set(currentBackendPid());
                advisoryLock.acquire(pair);
            }));
            Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

            assertThat(failure)
                    .isInstanceOf(RelationshipLockContentionException.class);
            assertThat(elapsed)
                    .isGreaterThanOrEqualTo(Duration.ofMillis(2500))
                    .isLessThan(Duration.ofSeconds(8));

            SQLException sqlException = findSqlException(failure);
            assertThat((Object) sqlException).isNotNull();
            assertThat(sqlException.getSQLState()).isEqualTo("55P03");

            String reusedConnectionTimeout = inTransaction(() -> {
                assertThat(currentBackendPid()).isEqualTo(waiterPid.get());
                return currentLockTimeout();
            });

            assertThat(reusedConnectionTimeout).isEqualTo("0");
            assertThat(advisoryLocksHeldBy(waiterPid.get())).isZero();
        } finally {
            closeConnections(reservedConnections);
            releaseHolder.countDown();
        }

        awaitFuture(holder);
    }

    @Test
    void unrelatedAcquisitionFailureIsNotClassifiedAsContention()
            throws Exception {
        UserPair pair = UserPair.of(FIRST, SECOND);
        CountDownLatch holderAcquired = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        CountDownLatch waiterReady = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        AtomicInteger waiterPid = new AtomicInteger();

        Future<Void> holder = executor.submit(() -> {
            inTransaction(() -> {
                holderPid.set(currentBackendPid());
                advisoryLock.acquire(pair);
                holderAcquired.countDown();
                await(releaseHolder);
            });
            return null;
        });

        await(holderAcquired);

        Future<Void> waiter = executor.submit(() -> {
            inTransaction(() -> {
                waiterPid.set(currentBackendPid());
                waiterReady.countDown();
                advisoryLock.acquire(pair);
            });
            return null;
        });

        Throwable failure;

        try {
            await(waiterReady);
            awaitDatabaseBlocking(waiterPid.get(), holderPid.get());

            assertThat(cancelBackend(waiterPid.get())).isTrue();
            failure = catchFutureFailure(waiter);
        } finally {
            releaseHolder.countDown();
        }

        awaitFuture(holder);

        assertThat(failure)
                .isNotInstanceOf(RelationshipLockContentionException.class);

        SQLException sqlException = findSqlException(failure);
        assertThat((Object) sqlException).isNotNull();
        assertThat(sqlException.getSQLState()).isEqualTo("57014");
    }

    private boolean currentTransactionHolds(long key) {
        Boolean result = jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_locks
                    WHERE locktype = 'advisory'
                      AND pid = pg_backend_pid()
                      AND objsubid = 1
                      AND (
                          (classid::bigint << 32)
                          | objid::bigint
                      ) = :lockKey
                )
                """)
                .param("lockKey", key)
                .query(Boolean.class)
                .single();

        return Boolean.TRUE.equals(result);
    }

    private boolean canAcquireInNewTransaction(long key) {
        return inTransaction(() -> Boolean.TRUE.equals(
                jdbcClient.sql("SELECT pg_try_advisory_xact_lock(:lockKey)")
                        .param("lockKey", key)
                        .query(Boolean.class)
                        .single()
        ));
    }

    private int currentBackendPid() {
        return ((Number) entityManager
                .createNativeQuery("SELECT pg_backend_pid()")
                .getSingleResult()).intValue();
    }

    private String currentLockTimeout() {
        return jdbcClient.sql("SHOW lock_timeout")
                .query(String.class)
                .single();
    }

    private void setLocalLockTimeout(String value) {
        jdbcClient.sql("SELECT set_config('lock_timeout', :value, true)")
                .param("value", value)
                .query(String.class)
                .single();
    }

    private int advisoryLocksHeldBy(int backendPid) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM pg_locks
                WHERE locktype = 'advisory'
                  AND pid = :backendPid
                """)
                .param("backendPid", backendPid)
                .query(Integer.class)
                .single();
    }

    private boolean cancelBackend(int backendPid) {
        return Boolean.TRUE.equals(
                jdbcClient.sql("SELECT pg_cancel_backend(:backendPid)")
                        .param("backendPid", backendPid)
                        .query(Boolean.class)
                        .single()
        );
    }

    private List<Connection> reserveConnections(int count)
            throws SQLException {
        List<Connection> connections = new ArrayList<>();

        try {
            for (int index = 0; index < count; index++) {
                connections.add(dataSource.getConnection());
            }
            return connections;
        } catch (SQLException exception) {
            closeConnections(connections);
            throw exception;
        }
    }

    private void closeConnections(List<Connection> connections) {
        SQLException failure = null;

        for (Connection connection : connections) {
            try {
                connection.close();
            } catch (SQLException exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }

        if (failure != null) {
            throw new AssertionError(
                    "Failed to release reserved pool connections",
                    failure
            );
        }
    }

    private void awaitDatabaseBlocking(int waitingPid, int blockingPid) {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);

        while (System.nanoTime() < deadline) {
            Boolean blocked = jdbcClient.sql("""
                    SELECT :blockingPid = ANY(pg_blocking_pids(:waitingPid))
                    """)
                    .param("blockingPid", blockingPid)
                    .param("waitingPid", waitingPid)
                    .query(Boolean.class)
                    .single();

            if (Boolean.TRUE.equals(blocked)) {
                return;
            }

            try {
                Thread.sleep(25);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Blocking inspection was interrupted", exception);
            }
        }

        throw new AssertionError("Expected PostgreSQL blocking was not observed");
    }

    private void await(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for test coordination");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Test coordination was interrupted", exception);
        }
    }

    private void awaitFuture(Future<?> future) throws Exception {
        awaitFuture(future, WAIT_SECONDS);
    }

    private void awaitFuture(
            Future<?> future,
            int timeoutSeconds
    ) throws Exception {
        try {
            future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (ExecutionException exception) {
            rethrow(exception.getCause());
        } catch (TimeoutException exception) {
            throw new AssertionError("Timed out waiting for worker", exception);
        }
    }

    private Throwable catchFutureFailure(Future<?> future) throws Exception {
        try {
            future.get(WAIT_SECONDS, TimeUnit.SECONDS);
            throw new AssertionError("Expected worker failure");
        } catch (ExecutionException exception) {
            return exception.getCause();
        } catch (TimeoutException exception) {
            throw new AssertionError("Timed out waiting for worker failure", exception);
        }
    }

    private Throwable catchFailure(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("Expected operation failure");
        } catch (AssertionError error) {
            throw error;
        } catch (Throwable failure) {
            return failure;
        }
    }

    private SQLException findSqlException(Throwable failure) {
        Throwable current = failure;

        while (current != null) {
            if (current instanceof SQLException sqlException) {
                return sqlException;
            }
            current = current.getCause();
        }

        return null;
    }

    private <T> T inTransaction(Supplier<T> operation) {
        return transactionTemplate.execute(status -> operation.get());
    }

    private void inTransaction(Runnable operation) {
        transactionTemplate.executeWithoutResult(status -> operation.run());
    }

    private void rethrow(Throwable failure) throws Exception {
        if (failure instanceof Exception exception) {
            throw exception;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new AssertionError("Unexpected worker failure", failure);
    }

    private static final class TestRollbackException
            extends RuntimeException {
    }
}
