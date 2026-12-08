package com.ping.backend.repository;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.UserPair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class PingPostgresLockIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant BASE_TIME =
            Instant.parse("2026-06-01T12:00:00.123456Z");

    private static final Instant EXPIRES_AT =
            BASE_TIME.plus(Duration.ofHours(2));

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PingRepository pingRepository;

    @Autowired
    private FriendshipRepository friendshipRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate txTemplate;

    private ExecutorService executor;

    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        txTemplate = new TransactionTemplate(transactionManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        txTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        txTemplate.setTimeout(15);

        executor = Executors.newFixedThreadPool(3);
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.shutdownNow();
        assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();

        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void aggregateForUpdate_blocksConcurrentLockPreservesTimeoutAndAllowsIndependentPings()
            throws Exception {
        UUID creator = createUser();
        UUID ping1 = UUID.randomUUID();
        UUID ping2 = UUID.randomUUID();
        persistPing(ping1, creator, "Ping 1");
        persistPing(ping2, creator, "Ping 2");

        assertThat(inTx(() -> pingRepository.findByIdForUpdate(UUID.randomUUID()))).isEmpty();
        assertThatThrownBy(() -> pingRepository.findByIdForUpdate(ping1))
                .isInstanceOf(IllegalTransactionStateException.class);

        inTxVoid(() -> {
            jdbcClient.sql("SET LOCAL lock_timeout = '12s'").update();
            assertThat(pingRepository.findByIdForUpdate(ping1)).isPresent();
            assertThat(jdbcClient.sql("SHOW lock_timeout").query(String.class).single())
                    .isEqualTo("12s");
        });

        CountDownLatch holderLocked = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        AtomicInteger waiterPid = new AtomicInteger();

        Future<?> holder = executor.submit(() -> inTxVoid(() -> {
            holderPid.set(currentBackendPid());
            Ping locked = pingRepository.findByIdForUpdate(ping1).orElseThrow();
            locked.editDetails("Locked Update", null, BASE_TIME.plusSeconds(10));
            pingRepository.flush();
            holderLocked.countDown();
            awaitLatch(releaseHolder);
        }));

        assertThat(holderLocked.await(5, TimeUnit.SECONDS)).isTrue();

        inTxVoid(() -> assertThat(pingRepository.findByIdForUpdate(ping2)).isPresent());

        Future<String> waiter = executor.submit(() -> inTx(() -> {
            waiterPid.set(currentBackendPid());
            Ping acquired = pingRepository.findByIdForUpdate(ping1).orElseThrow();
            return acquired.getLocationText();
        }));

        awaitBlockingPid(waiterPid, holderPid.get());
        releaseHolder.countDown();

        holder.get(10, TimeUnit.SECONDS);
        assertThat(waiter.get(10, TimeUnit.SECONDS)).isEqualTo("Locked Update");
    }

    @Test
    void aggregateForUpdate_timeoutThrowsPingLockContentionWithSqlState55P03AndRollsBackCleanly()
            throws Exception {
        UUID creator = createUser();
        UUID pingId = UUID.randomUUID();
        persistPing(pingId, creator, "Timeout Ping");

        CountDownLatch holderLocked = new CountDownLatch(1);
        CountDownLatch waiterFinished = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        AtomicInteger waiterPid = new AtomicInteger();

        Future<?> holder = executor.submit(() -> inTxVoid(() -> {
            holderPid.set(currentBackendPid());
            assertThat(pingRepository.findByIdForUpdate(pingId)).isPresent();
            holderLocked.countDown();
            awaitLatch(waiterFinished);
        }));

        assertThat(holderLocked.await(5, TimeUnit.SECONDS)).isTrue();

        Future<Throwable> waiter = executor.submit(() -> {
            try {
                return catchThrowable(() -> inTxVoid(() -> {
                    waiterPid.set(currentBackendPid());
                    pingRepository.findByIdForUpdate(pingId);
                }));
            } finally {
                waiterFinished.countDown();
            }
        });

        awaitBlockingPid(waiterPid, holderPid.get());
        Throwable thrown = waiter.get(10, TimeUnit.SECONDS);
        holder.get(10, TimeUnit.SECONDS);

        assertThat(thrown).isInstanceOf(PingLockContentionException.class);
        assertThat(thrown.getCause()).isInstanceOf(PSQLException.class);
        assertThat(((PSQLException) thrown.getCause()).getSQLState()).isEqualTo("55P03");

        assertThat(pingRepository.findScalarHeaderById(pingId)).isPresent();
    }

    @Test
    void friendshipForShare_allowsCompatibleReadersBlocksNonKeyUpdateAndNeverSubstitutesF2()
            throws Exception {
        UUID userA = createUser();
        UUID userB = createUser();
        UserPair pair = UserPair.of(userA, userB);
        UUID friendshipF1 = insertActiveFriendship(pair, BASE_TIME.minusSeconds(60));

        UUID unrelatedPairFriend = createUser();
        UserPair wrongPair = UserPair.of(userA, unrelatedPairFriend);

        assertThat(inTx(() -> friendshipRepository.lockActiveOwnedFriendshipIdForShare(
                friendshipF1,
                wrongPair
        ))).isEmpty();

        CountDownLatch reader1Locked = new CountDownLatch(1);
        CountDownLatch releaseReader1 = new CountDownLatch(1);

        Future<?> shared1 = executor.submit(() -> inTxVoid(() -> {
            assertThat(friendshipRepository.lockActiveOwnedFriendshipIdForShare(friendshipF1, pair))
                    .contains(friendshipF1);
            reader1Locked.countDown();
            awaitLatch(releaseReader1);
        }));
        assertThat(reader1Locked.await(5, TimeUnit.SECONDS)).isTrue();

        Optional<UUID> shared2 = executor.submit(() -> inTx(() ->
                friendshipRepository.lockActiveOwnedFriendshipIdForShare(friendshipF1, pair)
        )).get(5, TimeUnit.SECONDS);
        assertThat(shared2).contains(friendshipF1);
        releaseReader1.countDown();
        shared1.get(5, TimeUnit.SECONDS);

        CountDownLatch writerLocked = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        AtomicInteger writerPid = new AtomicInteger();
        AtomicInteger waiterPid = new AtomicInteger();

        Future<?> writer = executor.submit(() -> inTxVoid(() -> {
            writerPid.set(currentBackendPid());
            jdbcClient.sql("""
                    UPDATE friendships
                    SET ended_at = :endedAt, ended_by = :endedBy, end_reason = 'UNFRIENDED'
                    WHERE id = :id
                    """)
                    .param("id", friendshipF1)
                    .param("endedAt", OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC))
                    .param("endedBy", userA)
                    .update();
            writerLocked.countDown();
            awaitLatch(releaseWriter);
        }));
        assertThat(writerLocked.await(5, TimeUnit.SECONDS)).isTrue();

        Optional<UUID> keyShareBypass = executor.submit(() -> inTx(() ->
                jdbcClient.sql("SELECT id FROM friendships WHERE id = :id FOR KEY SHARE")
                        .param("id", friendshipF1)
                        .query(UUID.class)
                        .optional()
        )).get(5, TimeUnit.SECONDS);
        assertThat(keyShareBypass).isEqualTo(Optional.of(friendshipF1));

        Future<Optional<UUID>> waiterForShare = executor.submit(() -> inTx(() -> {
            waiterPid.set(currentBackendPid());
            return friendshipRepository.lockActiveOwnedFriendshipIdForShare(friendshipF1, pair);
        }));

        awaitBlockingPid(waiterPid, writerPid.get());
        releaseWriter.countDown();
        writer.get(10, TimeUnit.SECONDS);

        assertThat(waiterForShare.get(10, TimeUnit.SECONDS)).isEmpty();

        UUID friendshipF2 = insertActiveFriendship(pair, BASE_TIME.plusSeconds(10));
        assertThat(inTx(() -> friendshipRepository.findActiveFriendshipIdByPair(pair)))
                .contains(friendshipF2);
        assertThat(inTx(() -> friendshipRepository.lockActiveOwnedFriendshipIdForShare(friendshipF1, pair)))
                .isEmpty();

        CountDownLatch holderForShareLocked = new CountDownLatch(1);
        CountDownLatch releaseHolderForShare = new CountDownLatch(1);
        AtomicInteger sharePid = new AtomicInteger();
        AtomicInteger unfriendWaiterPid = new AtomicInteger();

        Future<?> shareHolder = executor.submit(() -> inTxVoid(() -> {
            sharePid.set(currentBackendPid());
            assertThat(friendshipRepository.lockActiveOwnedFriendshipIdForShare(friendshipF2, pair))
                    .contains(friendshipF2);
            holderForShareLocked.countDown();
            awaitLatch(releaseHolderForShare);
        }));
        assertThat(holderForShareLocked.await(5, TimeUnit.SECONDS)).isTrue();

        Future<Integer> unfriendWaiter = executor.submit(() -> inTx(() -> {
            unfriendWaiterPid.set(currentBackendPid());
            return jdbcClient.sql("""
                    UPDATE friendships
                    SET ended_at = :endedAt, ended_by = :endedBy, end_reason = 'BLOCKED'
                    WHERE id = :id
                    """)
                    .param("id", friendshipF2)
                    .param("endedAt", OffsetDateTime.ofInstant(BASE_TIME.plusSeconds(20), ZoneOffset.UTC))
                    .param("endedBy", userA)
                    .update();
        }));

        awaitBlockingPid(unfriendWaiterPid, sharePid.get());
        releaseHolderForShare.countDown();
        shareHolder.get(10, TimeUnit.SECONDS);
        assertThat(unfriendWaiter.get(10, TimeUnit.SECONDS)).isEqualTo(1);
    }

    @Test
    void batchFriendshipForShare_returnsOrderedPartnerMappingsDetectsMissingAndTimesOutCleanly()
            throws Exception {
        UUID actor = createUser();
        UUID partnerB = createUser();
        UUID partnerC = createUser();
        UUID endedPartner = createUser();
        UUID stranger = createUser();

        UserPair pairAB = UserPair.of(actor, partnerB);
        UserPair pairAC = UserPair.of(actor, partnerC);
        UserPair pairEnded = UserPair.of(actor, endedPartner);
        UserPair pairUnrelated = UserPair.of(partnerB, stranger);

        UUID fAB = insertActiveFriendship(pairAB, BASE_TIME.minusSeconds(60));
        UUID fAC = insertActiveFriendship(pairAC, BASE_TIME.minusSeconds(60));
        UUID fEnded = insertActiveFriendship(pairEnded, BASE_TIME.minusSeconds(60));
        UUID fUnrelated = insertActiveFriendship(pairUnrelated, BASE_TIME.minusSeconds(60));
        jdbcClient.sql("""
                UPDATE friendships
                SET ended_at = :endedAt, ended_by = :endedBy, end_reason = 'UNFRIENDED'
                WHERE id = :id
                """)
                .param("id", fEnded)
                .param("endedAt", OffsetDateTime.ofInstant(BASE_TIME.minusSeconds(10), ZoneOffset.UTC))
                .param("endedBy", actor)
                .update();

        assertThat(inTx(() -> friendshipRepository.lockActiveFriendshipsForShareOrdered(actor, List.of())))
                .isEmpty();

        List<LockedRecipientFriendship> locked = inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(
                        actor,
                        List.of(fAB, fAC, fEnded, fUnrelated)
                )
        );
        assertThat(locked).containsExactlyInAnyOrder(
                new LockedRecipientFriendship(partnerB, fAB),
                new LockedRecipientFriendship(partnerC, fAC)
        );
        assertThat(locked).hasSize(2);

        CountDownLatch holderLocked = new CountDownLatch(1);
        CountDownLatch waiterDone = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        AtomicInteger waiterPid = new AtomicInteger();

        Future<?> writer = executor.submit(() -> inTxVoid(() -> {
            holderPid.set(currentBackendPid());
            jdbcClient.sql("""
                    UPDATE friendships
                    SET ended_at = :endedAt, ended_by = :endedBy, end_reason = 'UNFRIENDED'
                    WHERE id = :id
                    """)
                    .param("id", fAC)
                    .param("endedAt", OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC))
                    .param("endedBy", actor)
                    .update();
            holderLocked.countDown();
            awaitLatch(waiterDone);
        }));
        assertThat(holderLocked.await(5, TimeUnit.SECONDS)).isTrue();

        Future<Throwable> waiter = executor.submit(() -> {
            try {
                return catchThrowable(() -> inTxVoid(() -> {
                    waiterPid.set(currentBackendPid());
                    friendshipRepository.lockActiveFriendshipsForShareOrdered(actor, List.of(fAB, fAC));
                }));
            } finally {
                waiterDone.countDown();
            }
        });

        awaitBlockingPid(waiterPid, holderPid.get());
        Throwable thrown = waiter.get(10, TimeUnit.SECONDS);
        writer.get(10, TimeUnit.SECONDS);

        assertThat(thrown).isInstanceOf(PingLockContentionException.class);
        assertThat(thrown.getCause()).isInstanceOf(PSQLException.class);
        assertThat(((PSQLException) thrown.getCause()).getSQLState()).isEqualTo("55P03");
    }

    @Test
    void batchFriendshipForShare_enforcesBoundsAndUnsignedCanonicalPairOrdering() {
        UUID actor = createUserWithId(UUID.fromString("7fffffff-ffff-ffff-ffff-fffffffffffe"));
        UUID lowPartner = createUserWithId(UUID.fromString("00000000-0000-0000-0000-000000000002"));
        UUID midPartner = createUserWithId(UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff"));
        UUID highBitPartner = createUserWithId(UUID.fromString("80000000-0000-0000-0000-000000000001"));

        UUID f1 = insertActiveFriendship(UserPair.of(actor, lowPartner), BASE_TIME.minusSeconds(60));
        UUID f2 = insertActiveFriendship(UserPair.of(actor, midPartner), BASE_TIME.minusSeconds(60));
        UUID f3 = insertActiveFriendship(UserPair.of(actor, highBitPartner), BASE_TIME.minusSeconds(60));

        assertThatThrownBy(() -> inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(actor, null)))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(null, List.of(f1))))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(
                        actor,
                        Collections.singletonList(null)
                )))
                .isInstanceOf(NullPointerException.class);

        List<UUID> oversizedUnique = new ArrayList<>();
        List<UUID> oversizedDuplicates = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            oversizedUnique.add(UUID.randomUUID());
            oversizedDuplicates.add(f1);
        }
        assertThatThrownBy(() -> inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(actor, oversizedUnique)))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 50");
        assertThatThrownBy(() -> inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(actor, oversizedDuplicates)))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 50");

        assertThat(highBitPartner.compareTo(lowPartner)).isNegative();

        List<LockedRecipientFriendship> orderedResult = inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(
                        actor,
                        List.of(f3, f1, f2, f1, f3)
                )
        );
        assertThat(orderedResult).containsExactly(
                new LockedRecipientFriendship(lowPartner, f1),
                new LockedRecipientFriendship(midPartner, f2),
                new LockedRecipientFriendship(highBitPartner, f3)
        );

        List<UUID> exactMaxBatch = new ArrayList<>(List.of(f3, f2, f1));
        while (exactMaxBatch.size() < 50) {
            exactMaxBatch.add(UUID.randomUUID());
        }
        List<LockedRecipientFriendship> maxResult = inTx(() ->
                friendshipRepository.lockActiveFriendshipsForShareOrdered(actor, exactMaxBatch)
        );
        assertThat(maxResult).containsExactly(
                new LockedRecipientFriendship(lowPartner, f1),
                new LockedRecipientFriendship(midPartner, f2),
                new LockedRecipientFriendship(highBitPartner, f3)
        );
    }

    private UUID createUserWithId(UUID id) {
        OffsetDateTime ts = OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', 'Unsigned User', :ts, :ts, :ts)
                """)
                .param("id", id)
                .param("email", id + "@example.com")
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private UUID createUser() {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', 'Lock User', :ts, :ts, :ts)
                """)
                .param("id", id)
                .param("email", id + "@example.com")
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private void persistPing(UUID pingId, UUID creator, String title) {
        inTxVoid(() -> {
            pingRepository.persist(Ping.create(
                    pingId,
                    creator,
                    title,
                    PingCategory.COFFEE,
                    null,
                    null,
                    PingAudienceType.ALL_FRIENDS,
                    null,
                    EXPIRES_AT,
                    null,
                    BASE_TIME
            ));
            pingRepository.flush();
        });
    }

    private UUID insertActiveFriendship(UserPair pair, Instant createdAt) {
        UUID id = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO friendships (id, user_low_id, user_high_id, created_at)
                VALUES (:id, :low, :high, :ts)
                """)
                .param("id", id)
                .param("low", pair.lowId())
                .param("high", pair.highId())
                .param("ts", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .update();
        return id;
    }

    private int currentBackendPid() {
        return jdbcClient.sql("SELECT pg_backend_pid()")
                .query(Integer.class)
                .single();
    }

    private void awaitBlockingPid(AtomicInteger waiterPidRef, int expectedBlockerPid)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            int waiterPid = waiterPidRef.get();
            if (waiterPid > 0) {
                Integer[] blockingPids = jdbcClient.sql("SELECT pg_blocking_pids(:pid)")
                        .param("pid", waiterPid)
                        .query((rs, rowNum) -> (Integer[]) rs.getArray(1).getArray())
                        .single();
                if (blockingPids != null) {
                    for (Integer blocker : blockingPids) {
                        if (blocker == expectedBlockerPid) {
                            return;
                        }
                    }
                }
            }
            TimeUnit.MILLISECONDS.sleep(25);
        }
        throw new AssertionError("Waiter PID did not report blocking PID " + expectedBlockerPid);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting on test latch", exception);
        }
    }

    private <T> T inTx(Supplier<T> supplier) {
        return txTemplate.execute(status -> supplier.get());
    }

    private void inTxVoid(Runnable runnable) {
        txTemplate.executeWithoutResult(status -> runnable.run());
    }
}
