package com.ping.backend.repository;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.UserProfile;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TransactionRequiredException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class UserProfileRepositoryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    private static final Instant UPDATED_AT =
            Instant.parse("2026-01-01T00:01:00.654321Z");

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserProfileRepository userProfileRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transactionTemplate;

    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void cleanupTestData() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("""
                    DELETE FROM users
                    WHERE id = :userId
                    """)
                    .param("userId", userId)
                    .update();
        }

        createdUserIds.clear();
    }

    @Test
    void repositoryInfrastructure_discoversCustomCommandFragment() {
        assertThat(postgres.isRunning()).isTrue();
        assertThat(userProfileRepository).isNotNull();
        assertThat(userProfileRepository)
                .isInstanceOf(UserProfileCommands.class);
    }

    @Test
    void findById_existingAndMissingProfiles_returnsExpectedResults() {
        UUID existingUserId = createUser();
        UUID missingUserId = createUser();
        persistProfile(existingUserId, newUsername());

        inTransaction(() -> {
            assertThat(userProfileRepository.findById(existingUserId))
                    .map(UserProfile::getUserId)
                    .contains(existingUserId);
            assertThat(userProfileRepository.findById(missingUserId))
                    .isEmpty();
        });
    }

    @Test
    void existsById_usersWithAndWithoutProfiles_returnsExpectedResults() {
        UUID profileUserId = createUser();
        UUID userWithoutProfileId = createUser();
        persistProfile(profileUserId, newUsername());

        inTransaction(() -> {
            assertThat(userProfileRepository.existsById(profileUserId))
                    .isTrue();
            assertThat(userProfileRepository.existsById(userWithoutProfileId))
                    .isFalse();
        });
    }

    @Test
    void findByUsername_exactCanonicalValue_returnsProfile() {
        UUID userId = createUser();
        String username = newUsername();
        persistProfile(userId, username);

        Optional<UserProfile> result = inTransaction(
                () -> userProfileRepository.findByUsername(username)
        );

        assertThat(result).isPresent();
        assertThat(result.orElseThrow().getUserId()).isEqualTo(userId);
    }

    @Test
    void findByUsername_missingValue_returnsEmpty() {
        createProfile();

        Optional<UserProfile> result = inTransaction(
                () -> userProfileRepository.findByUsername(newUsername())
        );

        assertThat(result).isEmpty();
    }

    @Test
    void findByUsername_nonCanonicalInputs_doNotSilentlyMatch() {
        String username = newUsername();
        persistProfile(createUser(), username);

        inTransaction(() -> {
            assertThat(userProfileRepository.findByUsername(
                    username.toUpperCase()
            )).isEmpty();
            assertThat(userProfileRepository.findByUsername(
                    " " + username + " "
            )).isEmpty();
            assertThat(userProfileRepository.findByUsername(
                    "@" + username
            )).isEmpty();
        });
    }

    @Test
    void existsByUsername_existingAndMissingValues_returnsExpectedResults() {
        String username = newUsername();
        persistProfile(createUser(), username);

        inTransaction(() -> {
            assertThat(userProfileRepository.existsByUsername(username))
                    .isTrue();
            assertThat(userProfileRepository.existsByUsername(newUsername()))
                    .isFalse();
        });
    }

    @Test
    void findAllById_mixedIds_returnsOnlyRequestedExistingProfiles() {
        UserProfile first = createProfile();
        UserProfile second = createProfile();
        UserProfile unrelated = createProfile();
        UUID missingId = createUser();

        List<UserProfile> result = inTransaction(
                () -> userProfileRepository.findAllById(List.of(
                        second.getUserId(),
                        missingId,
                        first.getUserId()
                ))
        );

        assertThat(result)
                .extracting(UserProfile::getUserId)
                .containsExactlyInAnyOrder(
                        first.getUserId(),
                        second.getUserId()
                )
                .doesNotContain(unrelated.getUserId(), missingId);
    }

    @Test
    void persist_newProfile_insertsAssignedSharedPrimaryKeyAndManagesEntity() {
        UUID userId = createUser();
        String username = newUsername();
        UserProfile profile = UserProfile.create(
                userId,
                username,
                CREATED_AT
        );

        inTransaction(() -> {
            userProfileRepository.persist(profile);
            assertThat(entityManager.contains(profile)).isTrue();
            userProfileRepository.flush();
            entityManager.clear();

            UserProfile reloaded = entityManager.find(
                    UserProfile.class,
                    userId
            );
            assertThat(reloaded).isNotNull();
            assertThat(reloaded.getUserId()).isEqualTo(userId);
            assertThat(reloaded.getUsername()).isEqualTo(username);
            assertThat(reloaded.getBio()).isNull();
            assertThat(reloaded.getAvatarObjectKey()).isNull();
            assertThat(reloaded.getFriendListVisibility())
                    .isEqualTo(FriendListVisibility.PRIVATE);
            assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
            assertThat(reloaded.getUpdatedAt()).isEqualTo(CREATED_AT);
        });

        assertThat(jdbcClient.sql("""
                SELECT username
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query(String.class)
                .single()).isEqualTo(username);
    }

    @Test
    void persist_withoutActiveTransaction_throwsTransactionRequiredException() {
        UserProfile profile = UserProfile.create(
                createUser(),
                newUsername(),
                CREATED_AT
        );

        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive()).isFalse();

        assertThatThrownBy(() -> userProfileRepository.persist(profile))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(TransactionRequiredException.class);
    }

    @Test
    void persist_duplicateSharedPrimaryKey_rejectsInsertWithoutOverwrite() {
        UUID userId = createUser();
        String originalUsername = newUsername();
        UserProfile original = UserProfile.create(
                userId,
                originalUsername,
                CREATED_AT
        );
        original.updateBio("original bio", UPDATED_AT);
        persistProfile(original);

        UserProfile duplicate = UserProfile.create(
                userId,
                newUsername(),
                UPDATED_AT
        );

        Throwable failure = catchThrowable(() -> inTransaction(() -> {
            userProfileRepository.persist(duplicate);
            userProfileRepository.flush();
        }));

        assertUniqueViolation(failure, "pk_user_profiles");

        UserProfile reloaded = inTransaction(
                () -> userProfileRepository.findById(userId).orElseThrow()
        );
        assertThat(reloaded.getUsername()).isEqualTo(originalUsername);
        assertThat(reloaded.getBio()).isEqualTo("original bio");
        assertThat(reloaded.getUpdatedAt()).isEqualTo(UPDATED_AT);
    }

    @Test
    void persist_duplicateUsername_rejectsInsertWithoutChangingOriginal() {
        String username = newUsername();
        UserProfile original = persistProfile(createUser(), username);
        UUID duplicateUserId = createUser();
        UserProfile duplicate = UserProfile.create(
                duplicateUserId,
                username,
                UPDATED_AT
        );

        Throwable failure = catchThrowable(() -> inTransaction(() -> {
            userProfileRepository.persist(duplicate);
            userProfileRepository.flush();
        }));

        assertUniqueViolation(failure, "uq_user_profiles_username");

        inTransaction(() -> {
            assertThat(userProfileRepository.findByUsername(username))
                    .map(UserProfile::getUserId)
                    .contains(original.getUserId());
            assertThat(userProfileRepository.findById(duplicateUserId))
                    .isEmpty();
        });
    }

    @Test
    void managedProfileUpdate_persistsThroughDirtyCheckingWithoutSave() {
        UserProfile original = createProfile();

        inTransaction(() -> {
            UserProfile managed = userProfileRepository.findById(
                    original.getUserId()
            ).orElseThrow();
            managed.updateBio("updated bio", UPDATED_AT);
            managed.updateAvatarObjectKey("avatars/profile.png", UPDATED_AT);
            managed.updateFriendListVisibility(
                    FriendListVisibility.FRIENDS_ONLY,
                    UPDATED_AT
            );
            userProfileRepository.flush();
        });

        UserProfile reloaded = inTransaction(
                () -> userProfileRepository.findById(
                        original.getUserId()
                ).orElseThrow()
        );
        assertThat(reloaded.getBio()).isEqualTo("updated bio");
        assertThat(reloaded.getAvatarObjectKey())
                .isEqualTo("avatars/profile.png");
        assertThat(reloaded.getFriendListVisibility())
                .isEqualTo(FriendListVisibility.FRIENDS_ONLY);
        assertThat(reloaded.getUpdatedAt()).isEqualTo(UPDATED_AT);
    }

    private UUID createUser() {
        UUID userId = UUID.randomUUID();

        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name)
                VALUES
                    (:id, :email, :passwordHash, :displayName)
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", "Test User")
                .update();

        createdUserIds.add(userId);
        return userId;
    }

    private UserProfile createProfile() {
        return persistProfile(createUser(), newUsername());
    }

    private UserProfile persistProfile(UUID userId, String username) {
        return persistProfile(UserProfile.create(
                userId,
                username,
                CREATED_AT
        ));
    }

    private UserProfile persistProfile(UserProfile profile) {
        inTransaction(() -> {
            userProfileRepository.persist(profile);
            userProfileRepository.flush();
        });
        return profile;
    }

    private String newUsername() {
        return "user_" + UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 12);
    }

    private void assertUniqueViolation(
            Throwable failure,
            String constraintName
    ) {
        assertThat(failure).isNotNull();
        PSQLException postgresException = findPostgresException(failure);
        assertThat(postgresException.getSQLState()).isEqualTo("23505");
        assertThat(postgresException.getServerErrorMessage()).isNotNull();
        assertThat(postgresException.getServerErrorMessage().getConstraint())
                .isEqualTo(constraintName);
    }

    private PSQLException findPostgresException(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof PSQLException postgresException) {
                return postgresException;
            }
            current = current.getCause();
        }
        throw new AssertionError("Expected PostgreSQL failure", failure);
    }

    private <T> T inTransaction(Supplier<T> operation) {
        return transactionTemplate.execute(status -> operation.get());
    }

    private void inTransaction(Runnable operation) {
        transactionTemplate.executeWithoutResult(status -> operation.run());
    }
}
