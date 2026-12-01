package com.ping.backend.repository;

import com.ping.backend.entity.UserBlock;
import com.ping.backend.entity.UserBlockId;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TransactionRequiredException;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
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
class UserBlockRepositoryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant CREATED_AT =
            Instant.parse("2026-01-01T00:00:00.123456Z");

    private static final Instant LATER =
            Instant.parse("2026-01-01T00:01:00.654321Z");

    @PersistenceContext
    private EntityManager entityManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserBlockRepository userBlockRepository;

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
    void repositoryInfrastructure_discoversBothCustomFragments() {
        assertThat(postgres.isRunning()).isTrue();
        assertThat(userBlockRepository)
                .isInstanceOf(UserBlockCommands.class)
                .isInstanceOf(UserBlockQueries.class);
    }

    @Test
    void persist_newBlock_insertsEmbeddedIdAndManagesEntity() {
        UUID blockerId = createUser();
        UUID blockedId = createUser();
        UserBlock block = newBlock(blockerId, blockedId, CREATED_AT);

        inTransaction(() -> {
            userBlockRepository.persist(block);
            assertThat(entityManager.contains(block)).isTrue();
            userBlockRepository.flush();
            entityManager.clear();

            UserBlock reloaded = entityManager.find(
                    UserBlock.class,
                    new UserBlockId(blockerId, blockedId)
            );
            assertThat(reloaded).isNotNull();
            assertThat(reloaded.getId().getBlockerId()).isEqualTo(blockerId);
            assertThat(reloaded.getId().getBlockedId()).isEqualTo(blockedId);
            assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
        });
    }

    @Test
    void persist_withoutActiveTransaction_isRejected() {
        UserBlock block = newBlock(createUser(), createUser(), CREATED_AT);

        assertThat(TransactionSynchronizationManager
                .isActualTransactionActive()).isFalse();
        assertThatThrownBy(() -> userBlockRepository.persist(block))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(TransactionRequiredException.class);
    }

    @Test
    void persist_duplicateCompositeId_doesNotOverwriteCreatedAt() {
        UUID blockerId = createUser();
        UUID blockedId = createUser();
        UserBlock original = persistBlock(newBlock(
                blockerId,
                blockedId,
                CREATED_AT
        ));
        UserBlock duplicate = newBlock(blockerId, blockedId, LATER);

        Throwable failure = catchThrowable(() -> inTransaction(() -> {
            userBlockRepository.persist(duplicate);
            userBlockRepository.flush();
        }));

        assertUniqueViolation(failure, "pk_user_blocks");
        UserBlock reloaded = inTransaction(
                () -> userBlockRepository.findById(
                        original.getId()
                ).orElseThrow()
        );
        assertThat(reloaded.getCreatedAt()).isEqualTo(CREATED_AT);
    }

    @Test
    void inheritedLookup_isExactAndDirectional() {
        UUID blockerId = createUser();
        UUID blockedId = createUser();
        UserBlock block = persistBlock(newBlock(
                blockerId,
                blockedId,
                CREATED_AT
        ));

        inTransaction(() -> {
            assertThat(userBlockRepository.findById(block.getId()))
                    .map(UserBlock::getCreatedAt)
                    .contains(CREATED_AT);
            assertThat(userBlockRepository.existsById(block.getId()))
                    .isTrue();
            assertThat(userBlockRepository.findById(
                    new UserBlockId(blockedId, blockerId)
            )).isEmpty();
            assertThat(userBlockRepository.existsById(
                    new UserBlockId(blockedId, blockerId)
            )).isFalse();
        });
    }

    @Test
    void existsEitherDirection_handlesOneWayReverseMutualAndUnrelatedBlocks() {
        UUID firstId = createUser();
        UUID secondId = createUser();
        UUID thirdId = createUser();
        UUID fourthId = createUser();
        UUID unrelatedFirstId = createUser();
        UUID unrelatedSecondId = createUser();

        assertThat(inTransaction(() -> userBlockRepository
                .existsEitherDirection(firstId, secondId))).isFalse();

        persistBlock(newBlock(firstId, secondId, CREATED_AT));
        assertBilateralExists(firstId, secondId);

        persistBlock(newBlock(fourthId, thirdId, CREATED_AT));
        assertBilateralExists(thirdId, fourthId);

        persistBlock(newBlock(secondId, firstId, LATER));
        assertBilateralExists(firstId, secondId);

        persistBlock(newBlock(
                unrelatedFirstId,
                unrelatedSecondId,
                CREATED_AT
        ));
        assertThat(inTransaction(() -> userBlockRepository
                .existsEitherDirection(firstId, unrelatedFirstId))).isFalse();
    }

    @Test
    void existsEitherDirection_rejectsNullAndReturnsFalseForSelfPair() {
        UUID userId = createUser();

        assertThat(userBlockRepository.existsEitherDirection(userId, userId))
                .isFalse();
        assertThatThrownBy(() -> userBlockRepository.existsEitherDirection(
                null,
                userId
        )).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> userBlockRepository.existsEitherDirection(
                userId,
                null
        )).isInstanceOf(NullPointerException.class);
    }

    @Test
    void existsEitherDirection_usesScalarQueryWithoutManagingEntity() {
        UUID blockerId = createUser();
        UUID blockedId = createUser();
        persistBlock(newBlock(blockerId, blockedId, CREATED_AT));

        inTransaction(() -> {
            Session session = entityManager.unwrap(Session.class);
            assertThat(session.getStatistics().getEntityCount()).isZero();
            assertThat(userBlockRepository.existsEitherDirection(
                    blockerId,
                    blockedId
            )).isTrue();
            assertThat(session.getStatistics().getEntityCount()).isZero();
        });
    }

    @Test
    void findBlockedUserIds_returnsOutgoingScalarsOnly() {
        UUID blockerId = createUser();
        UUID firstBlockedId = createUser();
        UUID secondBlockedId = createUser();
        UUID incomingBlockerId = createUser();
        UUID unrelatedBlockerId = createUser();
        UUID unrelatedBlockedId = createUser();
        persistBlock(newBlock(blockerId, firstBlockedId, CREATED_AT));
        persistBlock(newBlock(blockerId, secondBlockedId, LATER));
        persistBlock(newBlock(incomingBlockerId, blockerId, CREATED_AT));
        persistBlock(newBlock(
                unrelatedBlockerId,
                unrelatedBlockedId,
                CREATED_AT
        ));

        inTransaction(() -> {
            Session session = entityManager.unwrap(Session.class);
            assertThat(session.getStatistics().getEntityCount()).isZero();
            Slice<UUID> result = userBlockRepository.findBlockedUserIds(
                    blockerId,
                    PageRequest.of(0, 10)
            );

            assertThat(result.getContent())
                    .containsExactly(secondBlockedId, firstBlockedId)
                    .doesNotContain(blockerId, unrelatedBlockedId);
            assertThat(session.getStatistics().getEntityCount()).isZero();
        });
    }

    @Test
    void findBlockedUserIds_ordersTimestampDescThenBlockedIdAsc() {
        UUID blockerId = createUser();
        UUID oldestBlockedId = createUser(uuid(1));
        UUID newestSecondId = createUser(uuid(20));
        UUID newestFirstId = createUser(uuid(10));
        persistBlock(newBlock(blockerId, oldestBlockedId, CREATED_AT));
        persistBlock(newBlock(
                blockerId,
                newestSecondId,
                CREATED_AT.plusSeconds(1)
        ));
        persistBlock(newBlock(
                blockerId,
                newestFirstId,
                CREATED_AT.plusSeconds(1)
        ));

        Slice<UUID> result = blockedPage(blockerId, 0, 10);

        assertThat(result.getContent()).containsExactly(
                newestFirstId,
                newestSecondId,
                oldestBlockedId
        );
    }

    @Test
    void findBlockedUserIds_multiplePages_computesBoundariesAndHasNext() {
        UUID blockerId = createUser();
        List<UUID> blockedIds = List.of(
                createUser(uuid(11)),
                createUser(uuid(12)),
                createUser(uuid(13)),
                createUser(uuid(14)),
                createUser(uuid(15))
        );
        for (UUID blockedId : blockedIds) {
            persistBlock(newBlock(blockerId, blockedId, CREATED_AT));
        }

        assertSlice(blockedPage(blockerId, 0, 2),
                blockedIds.subList(0, 2), true);
        assertSlice(blockedPage(blockerId, 1, 2),
                blockedIds.subList(2, 4), true);
        assertSlice(blockedPage(blockerId, 2, 2),
                blockedIds.subList(4, 5), false);
    }

    @Test
    void findBlockedUserIds_exactPageSizeAndEmptyResult_haveNoNext() {
        UUID blockerId = createUser();
        UUID firstBlockedId = createUser(uuid(21));
        UUID secondBlockedId = createUser(uuid(22));
        persistBlock(newBlock(blockerId, firstBlockedId, CREATED_AT));
        persistBlock(newBlock(blockerId, secondBlockedId, CREATED_AT));

        assertSlice(
                blockedPage(blockerId, 0, 2),
                List.of(firstBlockedId, secondBlockedId),
                false
        );
        Slice<UUID> empty = blockedPage(createUser(), 0, 2);
        assertThat(empty.getContent()).isEmpty();
        assertThat(empty.hasNext()).isFalse();
    }

    @Test
    void findBlockedUserIds_rejectsUnsupportedPagination() {
        UUID blockerId = createUser();

        assertThatThrownBy(() -> userBlockRepository.findBlockedUserIds(
                blockerId,
                null
        )).isInstanceOf(NullPointerException.class);
        assertInvalidPagination(blockerId, Pageable.unpaged());
        assertInvalidPagination(blockerId, PageRequest.of(
                0,
                2,
                Sort.by("createdAt")
        ));
        assertInvalidPagination(blockerId, new TestPageable(-1, 2));
        assertInvalidPagination(blockerId, new TestPageable(0, 0));
        assertInvalidPagination(blockerId, new TestPageable(
                (long) Integer.MAX_VALUE + 1,
                2
        ));
        assertInvalidPagination(blockerId, new TestPageable(
                0,
                Integer.MAX_VALUE
        ));
    }

    @Test
    void delete_removesOnlyExactDirectionAndPreservesReverseTimestamp() {
        UUID firstId = createUser();
        UUID secondId = createUser();
        UserBlock forward = persistBlock(newBlock(
                firstId,
                secondId,
                CREATED_AT
        ));
        UserBlock reverse = persistBlock(newBlock(
                secondId,
                firstId,
                LATER
        ));

        inTransaction(() -> {
            UserBlock managed = userBlockRepository.findById(
                    forward.getId()
            ).orElseThrow();
            userBlockRepository.delete(managed);
            userBlockRepository.flush();
        });

        inTransaction(() -> {
            assertThat(userBlockRepository.findById(forward.getId()))
                    .isEmpty();
            assertThat(userBlockRepository.findById(reverse.getId()))
                    .map(UserBlock::getCreatedAt)
                    .contains(LATER);
            assertThat(userBlockRepository.existsById(reverse.getId()))
                    .isTrue();
        });
    }

    @Test
    void flushedDelete_allowsRecreatingSameCompositeIdentity() {
        UUID blockerId = createUser();
        UUID blockedId = createUser();
        UserBlock original = persistBlock(newBlock(
                blockerId,
                blockedId,
                CREATED_AT
        ));
        UserBlock replacement = newBlock(blockerId, blockedId, LATER);

        inTransaction(() -> {
            UserBlock managed = userBlockRepository.findById(
                    original.getId()
            ).orElseThrow();
            userBlockRepository.delete(managed);
            userBlockRepository.flush();
            entityManager.clear();
            userBlockRepository.persist(replacement);
            userBlockRepository.flush();
        });

        UserBlock reloaded = inTransaction(
                () -> userBlockRepository.findById(
                        replacement.getId()
                ).orElseThrow()
        );
        assertThat(reloaded.getCreatedAt()).isEqualTo(LATER);
    }

    private UUID createUser() {
        return createUser(UUID.randomUUID());
    }

    private UUID createUser(UUID userId) {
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

    private UserBlock newBlock(
            UUID blockerId,
            UUID blockedId,
            Instant createdAt
    ) {
        return UserBlock.create(blockerId, blockedId, createdAt);
    }

    private UserBlock persistBlock(UserBlock block) {
        inTransaction(() -> {
            userBlockRepository.persist(block);
            userBlockRepository.flush();
        });
        return block;
    }

    private void assertBilateralExists(UUID firstId, UUID secondId) {
        inTransaction(() -> {
            assertThat(userBlockRepository.existsEitherDirection(
                    firstId,
                    secondId
            )).isTrue();
            assertThat(userBlockRepository.existsEitherDirection(
                    secondId,
                    firstId
            )).isTrue();
        });
    }

    private Slice<UUID> blockedPage(
            UUID blockerId,
            int page,
            int pageSize
    ) {
        return inTransaction(() -> userBlockRepository.findBlockedUserIds(
                blockerId,
                PageRequest.of(page, pageSize)
        ));
    }

    private void assertSlice(
            Slice<UUID> slice,
            List<UUID> expectedIds,
            boolean hasNext
    ) {
        assertThat(slice.getContent()).containsExactlyElementsOf(expectedIds);
        assertThat(slice.hasNext()).isEqualTo(hasNext);
    }

    private void assertInvalidPagination(
            UUID blockerId,
            Pageable pageable
    ) {
        assertThatThrownBy(() -> userBlockRepository.findBlockedUserIds(
                blockerId,
                pageable
        )).isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalArgumentException.class);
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

    private UUID uuid(long value) {
        return new UUID(0, value);
    }

    private <T> T inTransaction(Supplier<T> operation) {
        return transactionTemplate.execute(status -> operation.get());
    }

    private void inTransaction(Runnable operation) {
        transactionTemplate.executeWithoutResult(status -> operation.run());
    }

    private record TestPageable(long offset, int pageSize)
            implements Pageable {

        @Override
        public int getPageNumber() {
            return 0;
        }

        @Override
        public int getPageSize() {
            return pageSize;
        }

        @Override
        public long getOffset() {
            return offset;
        }

        @Override
        public Sort getSort() {
            return Sort.unsorted();
        }

        @Override
        public Pageable next() {
            return this;
        }

        @Override
        public Pageable previousOrFirst() {
            return this;
        }

        @Override
        public Pageable first() {
            return this;
        }

        @Override
        public Pageable withPage(int pageNumber) {
            return this;
        }

        @Override
        public boolean hasPrevious() {
            return false;
        }
    }
}
