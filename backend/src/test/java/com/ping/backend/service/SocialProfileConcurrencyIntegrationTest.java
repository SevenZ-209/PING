package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.SocialProfileException;
import com.ping.backend.exception.SocialProfileFailureReason;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.VisibleSocialProfile;
import com.ping.backend.support.MutableClock;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=10",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(SocialProfileConcurrencyIntegrationTest.ClockConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class SocialProfileConcurrencyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant INITIAL_TIME =
            Instant.parse("2026-12-04T04:00:00.123456Z");
    private static final Instant WAITING_TIME = INITIAL_TIME.plusSeconds(60);
    private static final int WAIT_SECONDS = 15;

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock profileConcurrencyClock() {
            return new MutableClock(INITIAL_TIME, ZoneOffset.UTC);
        }
    }

    @Autowired
    private SocialProfileService profileService;
    @Autowired
    private SocialProfileQueryService queryService;
    @Autowired
    private FriendManagementService managementService;
    @Autowired
    private FriendRequestService requestService;
    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private MutableClock clock;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private EntityManager entityManager;
    @MockitoSpyBean
    private UserProfileRepository userProfileRepository;
    @MockitoSpyBean
    private UserRepository userRepository;

    private final List<UUID> createdUserIds = new ArrayList<>();
    private final List<CountDownLatch> releaseSignals =
            new CopyOnWriteArrayList<>();
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        clock.setInstant(INITIAL_TIME);
        executor = Executors.newFixedThreadPool(4);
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
    void bioAndVisibilitySerializeWithoutLosingIndependentFields() {
        UUID actorId = createEligibleUser("bio_visibility", "Actor");
        UserRow userBefore = userRow(actorId);
        ProfileWriterGate gate = coordinateProfileWriter(actorId);

        Future<Void> bio = submit(() -> {
            profileService.updateBio(actorId, "Committed bio");
            return null;
        });
        awaitLatch(gate.holderFlushed(), "bio holder flush");
        Future<Void> visibility = submit(() -> {
            managementService.updateFriendListVisibility(
                    actorId,
                    FriendListVisibility.PUBLIC
            );
            return null;
        });
        awaitLatch(gate.waiterEntered(), "visibility profile lock entry");
        awaitDatabaseBlocking(gate.waiterPid().get(), gate.holderPid().get());
        clock.setInstant(WAITING_TIME);
        gate.release().countDown();
        await(bio);
        await(visibility);

        ProfileRow result = profileRow(actorId);
        assertThat(result.username()).isEqualTo("bio_visibility");
        assertThat(result.bio()).isEqualTo("Committed bio");
        assertThat(result.avatarObjectKey()).isEqualTo("avatars/original");
        assertThat(result.visibility()).isEqualTo("PUBLIC");
        assertThat(result.updatedAt()).isEqualTo(WAITING_TIME);
        assertThat(userRow(actorId)).isEqualTo(userBefore);
    }

    @Test
    void displayNameAndBioSerializeOnProfileAndUserRows() {
        UUID actorId = createEligibleUser("display_bio", "Original");
        UserRow userBefore = userRow(actorId);
        CountDownLatch displayFlushed = new CountDownLatch(1);
        CountDownLatch release = trackedRelease();
        AtomicReference<Integer> displayPid = new AtomicReference<>();
        AtomicReference<Integer> bioPid = new AtomicReference<>();
        CountDownLatch bioEntered = new CountDownLatch(1);
        AtomicInteger profileLockCalls = new AtomicInteger();
        doAnswer(invocation -> {
            if (profileLockCalls.incrementAndGet() == 2) {
                bioPid.set(currentBackendPid());
                bioEntered.countDown();
            }
            return findProfileForUpdate(actorId);
        }).when(userProfileRepository).findByIdForUpdate(actorId);
        doAnswer(invocation -> {
            entityManager.flush();
            displayPid.set(currentBackendPid());
            displayFlushed.countDown();
            awaitLatch(release, "display holder release");
            return null;
        }).when(userRepository).flush();

        Future<Void> display = submit(() -> {
            profileService.updateDisplayName(actorId, "Replacement");
            return null;
        });
        awaitLatch(displayFlushed, "display flush");
        Future<Void> bio = submit(() -> {
            profileService.updateBio(actorId, "Waiting bio");
            return null;
        });
        awaitLatch(bioEntered, "bio profile lock entry");
        awaitDatabaseBlocking(bioPid.get(), displayPid.get());

        CountDownLatch userLockEntered = new CountDownLatch(1);
        AtomicReference<Integer> userWaiterPid = new AtomicReference<>();
        Future<Void> userLockWaiter = submit(() -> {
            TransactionTemplate template = requiresNewTransaction();
            template.executeWithoutResult(status -> {
                userWaiterPid.set(currentBackendPid());
                userLockEntered.countDown();
                userRepository.findByIdForUpdate(actorId).orElseThrow();
            });
            return null;
        });
        awaitLatch(userLockEntered, "user lock entry");
        awaitDatabaseBlocking(userWaiterPid.get(), displayPid.get());
        clock.setInstant(WAITING_TIME);
        release.countDown();
        await(display);
        await(bio);
        await(userLockWaiter);

        UserRow updatedUser = userRow(actorId);
        assertThat(updatedUser.displayName()).isEqualTo("Replacement");
        assertThat(updatedUser.updatedAt()).isEqualTo(INITIAL_TIME);
        assertThat(updatedUser.email()).isEqualTo(userBefore.email());
        assertThat(updatedUser.passwordHash()).isEqualTo(
                userBefore.passwordHash()
        );
        assertThat(updatedUser.verifiedAt()).isEqualTo(userBefore.verifiedAt());
        assertThat(profileRow(actorId).bio()).isEqualTo("Waiting bio");
        assertThat(profileRow(actorId).updatedAt()).isEqualTo(WAITING_TIME);
    }

    @Test
    void waitingDisplayNameReadsClockAfterProfileAndUserLocks() {
        UUID actorId = createEligibleUser("display_waiter", "Original");
        UserRow userBefore = userRow(actorId);
        ProfileRow profileBefore = profileRow(actorId);
        CountDownLatch holderLocked = new CountDownLatch(1);
        CountDownLatch release = trackedRelease();
        AtomicReference<Integer> holderPid = new AtomicReference<>();

        Future<Void> holder = submit(() -> {
            requiresNewTransaction().executeWithoutResult(status -> {
                userRepository.findByIdForUpdate(actorId).orElseThrow();
                holderPid.set(currentBackendPid());
                holderLocked.countDown();
                awaitLatch(release, "user-row holder release");
            });
            return null;
        });
        awaitLatch(holderLocked, "user-row holder lock");

        CountDownLatch profileLocked = new CountDownLatch(1);
        AtomicReference<Integer> waiterPid = new AtomicReference<>();
        doAnswer(invocation -> {
            var profile = findProfileForUpdate(actorId);
            waiterPid.set(currentBackendPid());
            profileLocked.countDown();
            return profile;
        }).when(userProfileRepository).findByIdForUpdate(actorId);

        Future<Void> mutation = submit(() -> {
            profileService.updateDisplayName(actorId, "Replacement");
            return null;
        });
        awaitLatch(profileLocked, "display-name profile lock");
        awaitDatabaseBlocking(waiterPid.get(), holderPid.get());
        clock.setInstant(WAITING_TIME);
        release.countDown();
        await(holder);
        await(mutation);

        UserRow updated = userRow(actorId);
        assertThat(updated.displayName()).isEqualTo("Replacement");
        assertThat(updated.updatedAt()).isEqualTo(WAITING_TIME);
        assertThat(updated.email()).isEqualTo(userBefore.email());
        assertThat(updated.passwordHash()).isEqualTo(
                userBefore.passwordHash()
        );
        assertThat(updated.verifiedAt()).isEqualTo(userBefore.verifiedAt());
        assertThat(profileRow(actorId)).isEqualTo(profileBefore);
    }

    @Test
    void waitingEquivalentBioBecomesNoOpAndPreservesCommittedTimestamp() {
        UUID actorId = createEligibleUser("bio_noop", "Actor");
        ProfileWriterGate gate = coordinateProfileWriter(actorId);

        Future<Void> first = submit(() -> {
            profileService.updateBio(actorId, "Same bio");
            return null;
        });
        awaitLatch(gate.holderFlushed(), "bio holder flush");
        Future<Void> second = submit(() -> {
            profileService.updateBio(actorId, "Same bio");
            return null;
        });
        awaitLatch(gate.waiterEntered(), "waiting bio lock entry");
        awaitDatabaseBlocking(gate.waiterPid().get(), gate.holderPid().get());
        clock.setInstant(WAITING_TIME);
        gate.release().countDown();
        await(first);
        await(second);

        ProfileRow result = profileRow(actorId);
        assertThat(result.bio()).isEqualTo("Same bio");
        assertThat(result.updatedAt()).isEqualTo(INITIAL_TIME);
        assertThat(gate.flushCalls()).hasValue(1);
    }

    @Test
    void distinctAccountsAreNotSerializedByProfileLock() {
        UUID firstId = createEligibleUser("independent_first", "First");
        UUID secondId = createEligibleUser("independent_second", "Second");
        CountDownLatch holderFlushed = new CountDownLatch(1);
        CountDownLatch release = trackedRelease();
        AtomicInteger flushCalls = new AtomicInteger();
        doAnswer(invocation -> {
            entityManager.flush();
            if (flushCalls.incrementAndGet() == 1) {
                holderFlushed.countDown();
                awaitLatch(release, "independent holder release");
            }
            return null;
        }).when(userProfileRepository).flush();

        Future<Void> first = submit(() -> {
            profileService.updateBio(firstId, "First bio");
            return null;
        });
        awaitLatch(holderFlushed, "first account flush");
        Future<Void> second = submit(() -> {
            profileService.updateBio(secondId, "Second bio");
            return null;
        });

        await(second);
        assertThat(first.isDone()).isFalse();
        release.countDown();
        await(first);
        assertThat(profileRow(firstId).bio()).isEqualTo("First bio");
        assertThat(profileRow(secondId).bio()).isEqualTo("Second bio");
    }

    @Test
    void visibleProfileReadKeepsProfileAuthorizationAndCountSnapshot() {
        UUID viewerId = createEligibleUser("profile_snapshot_viewer", "Viewer");
        UUID targetId = createEligibleUser("profile_snapshot_target", "Target");
        setProfileDetails(targetId, "Original bio", "avatars/target");
        UUID requestId = requestService.send(viewerId, targetId);
        requestService.accept(targetId, requestId);
        CountDownLatch profileSelected = new CountDownLatch(1);
        CountDownLatch release = trackedRelease();
        AtomicInteger pauses = new AtomicInteger();
        doAnswer(invocation -> {
            Object result = java.util.Optional.ofNullable(
                    entityManager.find(UserProfile.class, targetId)
            );
            if (pauses.compareAndSet(0, 1)) {
                profileSelected.countDown();
                awaitLatch(release, "profile snapshot release");
            }
            return result;
        }).when(userProfileRepository).findById(targetId);

        Future<VisibleSocialProfile> running = submit(() ->
                queryService.getVisibleSocialProfile(viewerId, targetId)
        );
        awaitLatch(profileSelected, "target profile selection");
        managementService.block(viewerId, targetId);
        release.countDown();

        VisibleSocialProfile originalSnapshot = await(running);
        assertThat(originalSnapshot.username())
                .isEqualTo("profile_snapshot_target");
        assertThat(originalSnapshot.bio()).isEqualTo("Original bio");
        assertThat(originalSnapshot.avatarObjectKey())
                .isEqualTo("avatars/target");
        assertThat(originalSnapshot.friendCount())
                .isEqualTo(OptionalLong.of(1));
        assertThatThrownBy(() -> queryService.getVisibleSocialProfile(
                viewerId,
                targetId
        )).isInstanceOfSatisfying(
                SocialProfileException.class,
                failure -> assertThat(failure.getReason()).isEqualTo(
                        SocialProfileFailureReason.PROFILE_NOT_ACCESSIBLE
                )
        );
    }

    private ProfileWriterGate coordinateProfileWriter(UUID actorId) {
        CountDownLatch holderFlushed = new CountDownLatch(1);
        CountDownLatch waiterEntered = new CountDownLatch(1);
        CountDownLatch release = trackedRelease();
        AtomicReference<Integer> holderPid = new AtomicReference<>();
        AtomicReference<Integer> waiterPid = new AtomicReference<>();
        AtomicInteger lockCalls = new AtomicInteger();
        AtomicInteger flushCalls = new AtomicInteger();
        doAnswer(invocation -> {
            if (lockCalls.incrementAndGet() == 2) {
                waiterPid.set(currentBackendPid());
                waiterEntered.countDown();
            }
            return findProfileForUpdate(actorId);
        }).when(userProfileRepository).findByIdForUpdate(actorId);
        doAnswer(invocation -> {
            entityManager.flush();
            if (flushCalls.incrementAndGet() == 1) {
                holderPid.set(currentBackendPid());
                holderFlushed.countDown();
                awaitLatch(release, "profile holder release");
            }
            return null;
        }).when(userProfileRepository).flush();
        return new ProfileWriterGate(
                holderFlushed,
                waiterEntered,
                release,
                holderPid,
                waiterPid,
                flushCalls
        );
    }

    private UUID createEligibleUser(String username, String displayName) {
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
                .param("displayName", displayName)
                .param("verifiedAt", dbTime(INITIAL_TIME), Types.TIMESTAMP_WITH_TIMEZONE)
                .param("createdAt", dbTime(INITIAL_TIME.minusSeconds(60)))
                .param("updatedAt", dbTime(INITIAL_TIME.minusSeconds(60)))
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (
                    user_id, username, avatar_object_key,
                    created_at, updated_at
                ) VALUES (
                    :userId, :username, 'avatars/original',
                    :createdAt, :updatedAt
                )
                """)
                .param("userId", userId)
                .param("username", username)
                .param("createdAt", dbTime(INITIAL_TIME.minusSeconds(60)))
                .param("updatedAt", dbTime(INITIAL_TIME.minusSeconds(60)))
                .update();
        createdUserIds.add(userId);
        return userId;
    }

    private void setProfileDetails(
            UUID userId,
            String bio,
            String avatarObjectKey
    ) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET bio = :bio, avatar_object_key = :avatarObjectKey
                WHERE user_id = :userId
                """)
                .param("bio", bio)
                .param("avatarObjectKey", avatarObjectKey)
                .param("userId", userId)
                .update();
    }

    private UserRow userRow(UUID userId) {
        return jdbcClient.sql("""
                SELECT display_name, email, password_hash,
                       email_verified_at, updated_at
                FROM users WHERE id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new UserRow(
                        row.getString("display_name"),
                        row.getString("email"),
                        row.getString("password_hash"),
                        row.getObject("email_verified_at", OffsetDateTime.class)
                                .toInstant(),
                        row.getObject("updated_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .single();
    }

    private ProfileRow profileRow(UUID userId) {
        return jdbcClient.sql("""
                SELECT username, bio, avatar_object_key,
                       friend_list_visibility, updated_at
                FROM user_profiles WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new ProfileRow(
                        row.getString("username"),
                        row.getString("bio"),
                        row.getString("avatar_object_key"),
                        row.getString("friend_list_visibility"),
                        row.getObject("updated_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .single();
    }

    private TransactionTemplate requiresNewTransaction() {
        TransactionTemplate template = new TransactionTemplate(
                transactionManager
        );
        template.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );
        return template;
    }

    private int currentBackendPid() {
        return jdbcClient.sql("SELECT pg_backend_pid()")
                .query(Integer.class)
                .single();
    }

    private java.util.Optional<UserProfile> findProfileForUpdate(UUID userId) {
        return java.util.Optional.ofNullable(entityManager.find(
                UserProfile.class,
                userId,
                LockModeType.PESSIMISTIC_WRITE
        ));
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

    private CountDownLatch trackedRelease() {
        CountDownLatch release = new CountDownLatch(1);
        releaseSignals.add(release);
        return release;
    }

    private <T> Future<T> submit(Callable<T> operation) {
        return executor.submit(operation);
    }

    private <T> T await(Future<T> future) {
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

    private static OffsetDateTime dbTime(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private record UserRow(
            String displayName,
            String email,
            String passwordHash,
            Instant verifiedAt,
            Instant updatedAt
    ) {
    }

    private record ProfileRow(
            String username,
            String bio,
            String avatarObjectKey,
            String visibility,
            Instant updatedAt
    ) {
    }

    private record ProfileWriterGate(
            CountDownLatch holderFlushed,
            CountDownLatch waiterEntered,
            CountDownLatch release,
            AtomicReference<Integer> holderPid,
            AtomicReference<Integer> waiterPid,
            AtomicInteger flushCalls
    ) {
    }
}
