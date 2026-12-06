package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialOnboardingException;
import com.ping.backend.exception.SocialOnboardingFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.support.MutableClock;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=8",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(SocialOnboardingConcurrencyIntegrationTest.ClockConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class SocialOnboardingConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-12-04T02:00:00.123456Z");
    private static final Instant WAITING_TIME = INITIAL_TIME.plusSeconds(60);
    private static final int WAIT_SECONDS = 15;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock onboardingConcurrencyClock() {
            return new MutableClock(INITIAL_TIME, ZoneOffset.UTC);
        }
    }

    @Autowired
    private SocialOnboardingService onboardingService;
    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private MutableClock clock;
    @Autowired
    private EntityManager entityManager;
    @MockitoSpyBean
    private UserRepository userRepository;
    @MockitoSpyBean
    private UserProfileRepository userProfileRepository;

    private final List<UUID> createdUserIds = new ArrayList<>();
    private final List<CountDownLatch> releaseSignals =
            new CopyOnWriteArrayList<>();
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        clock.setInstant(INITIAL_TIME);
        executor = Executors.newFixedThreadPool(3);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        releaseSignals.forEach(CountDownLatch::countDown);
        releaseSignals.clear();
        executor.shutdownNow();
        assertThat(executor.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS))
                .isTrue();
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void sameAccountEquivalentUsernameSerializesAndRemainsIdempotent() {
        UUID actorId = createVerifiedUser();
        RowLockRace race = coordinateSameAccount(actorId);

        Future<Outcome> first = submit(() -> capture(() -> {
            onboardingService.completeOnboarding(actorId, "  Race.User  ");
            return null;
        }));
        awaitLatch(race.holderFlushed(), "holder profile flush");

        Future<Outcome> second = submit(() -> capture(() -> {
            onboardingService.completeOnboarding(actorId, "RACE.USER");
            return null;
        }));
        awaitLatch(race.waiterEntered(), "waiting user lock query");
        awaitDatabaseBlocking(race.waiterPid().get(), race.holderPid().get());
        clock.setInstant(WAITING_TIME);
        race.release().countDown();

        assertThat(await(first).failure()).isNull();
        assertThat(await(second).failure()).isNull();
        assertThat(profileCount(actorId)).isEqualTo(1);
        assertThat(profile(actorId)).isEqualTo(new ProfileRow(
                "race.user",
                null,
                null,
                "PRIVATE",
                INITIAL_TIME,
                INITIAL_TIME
        ));
    }

    @Test
    void sameAccountDifferentUsernamePreservesFirstCommit() {
        UUID actorId = createVerifiedUser();
        RowLockRace race = coordinateSameAccount(actorId);

        Future<Outcome> first = submit(() -> capture(() -> {
            onboardingService.completeOnboarding(actorId, "first.user");
            return null;
        }));
        awaitLatch(race.holderFlushed(), "holder profile flush");
        Future<Outcome> second = submit(() -> capture(() -> {
            onboardingService.completeOnboarding(actorId, "second.user");
            return null;
        }));
        awaitLatch(race.waiterEntered(), "waiting user lock query");
        awaitDatabaseBlocking(race.waiterPid().get(), race.holderPid().get());
        clock.setInstant(WAITING_TIME);
        race.release().countDown();

        assertThat(await(first).failure()).isNull();
        assertOnboardingFailure(
                await(second).failure(),
                SocialOnboardingFailureReason.ALREADY_ONBOARDED
        );
        assertThat(profileCount(actorId)).isEqualTo(1);
        assertThat(profile(actorId)).isEqualTo(new ProfileRow(
                "first.user",
                null,
                null,
                "PRIVATE",
                INITIAL_TIME,
                INITIAL_TIME
        ));
    }

    @Test
    void differentAccountsSameUsernameContendOnUniqueConstraint() {
        UUID winnerId = createVerifiedUser();
        UUID loserId = createVerifiedUser();
        UniqueRace race = coordinateUniqueClaim();

        Future<Outcome> winner = submit(() -> capture(() -> {
            onboardingService.completeOnboarding(winnerId, "shared.user");
            return null;
        }));
        awaitLatch(race.holderFlushed(), "winning profile flush");
        clock.setInstant(WAITING_TIME);
        Future<Outcome> loser = submit(() -> capture(() -> {
            onboardingService.completeOnboarding(loserId, "SHARED.USER");
            return null;
        }));
        awaitLatch(race.waiterFlushEntered(), "losing profile flush");
        awaitDatabaseBlocking(race.waiterPid().get(), race.holderPid().get());
        race.release().countDown();

        assertThat(await(winner).failure()).isNull();
        Throwable losingFailure = await(loser).failure();
        assertOnboardingFailure(
                losingFailure,
                SocialOnboardingFailureReason.USERNAME_TAKEN
        );
        PSQLException postgresFailure = postgresFailure(losingFailure);
        assertThat(postgresFailure.getSQLState()).isEqualTo("23505");
        assertThat(postgresFailure.getServerErrorMessage()).isNotNull();
        assertThat(postgresFailure.getServerErrorMessage().getConstraint())
                .isEqualTo("uq_user_profiles_username");
        assertThat(profile(winnerId).username()).isEqualTo("shared.user");
        assertThat(profileCount(loserId)).isZero();
        assertThat(race.persistCalls()).hasValue(2);
    }

    private RowLockRace coordinateSameAccount(UUID actorId) {
        CountDownLatch holderFlushed = new CountDownLatch(1);
        CountDownLatch waiterEntered = new CountDownLatch(1);
        CountDownLatch release = trackedRelease();
        AtomicReference<Integer> holderPid = new AtomicReference<>();
        AtomicReference<Integer> waiterPid = new AtomicReference<>();
        AtomicInteger lockCalls = new AtomicInteger();

        doAnswer(invocation -> {
            int call = lockCalls.incrementAndGet();
            if (call == 2) {
                waiterPid.set(currentBackendPid());
                waiterEntered.countDown();
            }
            return findUserForUpdate(actorId);
        }).when(userRepository).findByIdForUpdate(actorId);
        doAnswer(invocation -> {
            UserProfile profile = invocation.getArgument(0);
            entityManager.persist(profile);
            entityManager.flush();
            holderPid.set(currentBackendPid());
            holderFlushed.countDown();
            awaitLatch(release, "onboarding holder release");
            return null;
        }).when(userProfileRepository).persist(any(UserProfile.class));

        return new RowLockRace(
                holderFlushed,
                waiterEntered,
                release,
                holderPid,
                waiterPid
        );
    }

    private UniqueRace coordinateUniqueClaim() {
        CountDownLatch holderFlushed = new CountDownLatch(1);
        CountDownLatch waiterFlushEntered = new CountDownLatch(1);
        CountDownLatch release = trackedRelease();
        AtomicReference<Integer> holderPid = new AtomicReference<>();
        AtomicReference<Integer> waiterPid = new AtomicReference<>();
        AtomicInteger persistCalls = new AtomicInteger();

        doAnswer(invocation -> {
            int call = persistCalls.incrementAndGet();
            int pid = currentBackendPid();
            UserProfile profile = invocation.getArgument(0);
            entityManager.persist(profile);
            if (call == 1) {
                entityManager.flush();
                holderPid.set(pid);
                holderFlushed.countDown();
                awaitLatch(release, "unique holder release");
                return null;
            }
            waiterPid.set(pid);
            waiterFlushEntered.countDown();
            return null;
        }).when(userProfileRepository).persist(any(UserProfile.class));

        return new UniqueRace(
                holderFlushed,
                waiterFlushEntered,
                release,
                holderPid,
                waiterPid,
                persistCalls
        );
    }

    private UUID createVerifiedUser() {
        UUID userId = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    email_verified_at, created_at, updated_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :verifiedAt, :createdAt, :updatedAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "synthetic-password-hash")
                .param("displayName", "Synthetic User")
                .param("verifiedAt", dbTime(INITIAL_TIME), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("createdAt", dbTime(INITIAL_TIME.minusSeconds(60)))
                .param("updatedAt", dbTime(INITIAL_TIME.minusSeconds(60)))
                .update();
        createdUserIds.add(userId);
        return userId;
    }

    private ProfileRow profile(UUID userId) {
        return jdbcClient.sql("""
                SELECT username, bio, avatar_object_key,
                       friend_list_visibility, created_at, updated_at
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new ProfileRow(
                        row.getString("username"),
                        row.getString("bio"),
                        row.getString("avatar_object_key"),
                        row.getString("friend_list_visibility"),
                        row.getObject("created_at", OffsetDateTime.class)
                                .toInstant(),
                        row.getObject("updated_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .single();
    }

    private long profileCount(UUID userId) {
        return jdbcClient.sql("""
                SELECT count(*) FROM user_profiles WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(Long.class)
                .single();
    }

    private void awaitDatabaseBlocking(int waitingPid, int blockingPid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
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
            pollPause();
        }
        throw new AssertionError("PostgreSQL blocking was not observed");
    }

    private int currentBackendPid() {
        return jdbcClient.sql("SELECT pg_backend_pid()")
                .query(Integer.class)
                .single();
    }

    private java.util.Optional<User> findUserForUpdate(UUID userId) {
        return java.util.Optional.ofNullable(entityManager.find(
                User.class,
                userId,
                LockModeType.PESSIMISTIC_WRITE
        ));
    }

    private CountDownLatch trackedRelease() {
        CountDownLatch release = new CountDownLatch(1);
        releaseSignals.add(release);
        return release;
    }

    private Outcome capture(Callable<Object> operation) {
        try {
            return new Outcome(operation.call(), null);
        } catch (Throwable failure) {
            return new Outcome(null, failure);
        }
    }

    private Future<Outcome> submit(Callable<Outcome> operation) {
        return executor.submit(operation);
    }

    private Outcome await(Future<Outcome> future) {
        try {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Worker interrupted", exception);
        } catch (ExecutionException | TimeoutException exception) {
            future.cancel(true);
            throw new AssertionError("Worker failed or timed out", exception);
        }
    }

    private void awaitLatch(CountDownLatch latch, String description) {
        try {
            assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    .as(description)
                    .isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(description, exception);
        }
    }

    private void pollPause() {
        try {
            TimeUnit.MILLISECONDS.sleep(25);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Lock inspection interrupted", exception);
        }
    }

    private void assertOnboardingFailure(
            Throwable failure,
            SocialOnboardingFailureReason reason
    ) {
        assertThat(failure).isInstanceOfSatisfying(
                SocialOnboardingException.class,
                exception -> assertThat(exception.getReason())
                        .isEqualTo(reason)
        );
    }

    private PSQLException postgresFailure(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof PSQLException postgresException) {
                return postgresException;
            }
            current = current.getCause();
        }
        throw new AssertionError("PostgreSQL failure not found", failure);
    }

    private static OffsetDateTime dbTime(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private record Outcome(Object value, Throwable failure) {
    }

    private record ProfileRow(
            String username,
            String bio,
            String avatarObjectKey,
            String visibility,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    private record RowLockRace(
            CountDownLatch holderFlushed,
            CountDownLatch waiterEntered,
            CountDownLatch release,
            AtomicReference<Integer> holderPid,
            AtomicReference<Integer> waiterPid
    ) {
    }

    private record UniqueRace(
            CountDownLatch holderFlushed,
            CountDownLatch waiterFlushEntered,
            CountDownLatch release,
            AtomicReference<Integer> holderPid,
            AtomicReference<Integer> waiterPid,
            AtomicInteger persistCalls
    ) {
    }
}
