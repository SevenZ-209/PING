package com.ping.backend.repository;

import com.ping.backend.service.model.DiscoveryCandidate;
import com.ping.backend.validation.UserSearchInputNormalizer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class UserDiscoveryRepositoryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant CREATED_AT =
            Instant.parse("2026-12-04T00:00:00.123456Z");

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private UserProfileRepository userProfileRepository;
    @Autowired
    private UserSearchInputNormalizer inputNormalizer;
    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private EntityManagerFactory entityManagerFactory;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<UUID> createdUserIds = new ArrayList<>();
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void cleanup() {
        for (UUID userId : createdUserIds) {
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void repositoryFragmentAndEmptySearchShortCircuitAreAvailable() {
        UUID viewerId = createUser(
                true,
                true,
                "Viewer",
                "empty_viewer",
                null
        );
        Statistics statistics = statistics();
        statistics.clear();

        Slice<DiscoveryCandidate> result = search(
                viewerId,
                UserSearchCriteria.empty(),
                PageRequest.of(0, 10)
        );

        assertThat(userRepository).isInstanceOf(UserDiscoveryQueries.class);
        assertThat(result).isEmpty();
        assertThat(result.hasNext()).isFalse();
        assertThat(statistics.getPrepareStatementCount()).isZero();
    }

    @Test
    void productionUserAndProfileLockQueriesAcquirePessimisticWrite() {
        UUID userId = createUser(
                true,
                true,
                "Lock Target",
                "lock_target",
                null
        );

        transactionTemplate.executeWithoutResult(status -> {
            var user = userRepository.findByIdForUpdate(userId).orElseThrow();
            assertThat(entityManager.getLockMode(user))
                    .isEqualTo(LockModeType.PESSIMISTIC_WRITE);

            var profile = userProfileRepository.findByIdForUpdate(userId)
                    .orElseThrow();
            assertThat(entityManager.getLockMode(profile))
                    .isEqualTo(LockModeType.PESSIMISTIC_WRITE);
        });
    }

    @Test
    void usernameAndDisplayModesUseApprovedMatchingAndRanking() {
        UUID viewerId = createUser(
                true, true, "Viewer", "match_viewer", null
        );
        UUID exactId = createUser(
                true, true, "Minh Display", "minh", null
        );
        UUID displayOnlyId = createUser(
                true, true, "MINH Anh", "aaa_candidate", null
        );
        createUser(true, true, "Other", "minh_prefix", null);
        createUser(
                true,
                true,
                "No Match",
                "email_only",
                null,
                "minh@example.com"
        );

        Slice<DiscoveryCandidate> ordinary = search(
                viewerId,
                inputNormalizer.normalize("MINH"),
                PageRequest.of(0, 10)
        );
        Slice<DiscoveryCandidate> usernameOnly = search(
                viewerId,
                inputNormalizer.normalize("@MINH"),
                PageRequest.of(0, 10)
        );

        assertThat(ids(ordinary)).containsExactly(exactId, displayOnlyId);
        assertThat(ids(usernameOnly)).containsExactly(exactId);
        assertThat(ordinary.getContent()).hasSize(2);
    }

    @Test
    void displayMatchingIsCaseAccentAndVietnameseDInsensitive() {
        UUID viewerId = createUser(
                true, true, "Viewer", "viet_viewer", null
        );
        UUID nguyenId = createUser(
                true,
                true,
                "Nguyễn Đặng",
                "nguyen_dang",
                null
        );
        UUID doId = createUser(
                true, true, "ĐỖ Minh", "do_minh", null
        );

        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("nguyen dang"),
                PageRequest.of(0, 10)
        ))).containsExactly(nguyenId);
        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("do minh"),
                PageRequest.of(0, 10)
        ))).containsExactly(doId);
        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("NGUYỄN ĐẶNG"),
                PageRequest.of(0, 10)
        ))).containsExactly(nguyenId);
    }

    @Test
    void displayWildcardsAndEscapeCharacterAreMatchedLiterally() {
        UUID viewerId = createUser(
                true, true, "Viewer", "literal_viewer", null
        );
        UUID percentId = createUser(
                true, true, "Rate 100%", "literal_percent", null
        );
        UUID underscoreId = createUser(
                true, true, "under_score", "literal_under", null
        );
        UUID slashId = createUser(
                true, true, "path\\name", "literal_slash", null
        );
        createUser(true, true, "Rate 100X", "control_percent", null);
        createUser(true, true, "underXscore", "control_under", null);

        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("100%"),
                PageRequest.of(0, 10)
        ))).containsExactly(percentId);
        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("under_score"),
                PageRequest.of(0, 10)
        ))).containsExactly(underscoreId);
        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("path\\name"),
                PageRequest.of(0, 10)
        ))).containsExactly(slashId);
    }

    @Test
    void unaccentConvertsFullwidthLikeCharactersToAscii() {
        String fullwidthCharacters = "％＿＼";

        String normalized = jdbcClient.sql("""
                SELECT public.unaccent(CAST(:value AS text))
                """)
                .param("value", fullwidthCharacters)
                .query(String.class)
                .single();

        assertThat(normalized).isEqualTo("%_\\");

    }

    @Test
    void fullwidthPercentIsMatchedLiterallyAfterNormalization() {
        UUID viewerId = createUser(
                true, true, "Viewer", "fullwidth_percent_viewer", null
        );
        UUID literalId = createUser(
                true, true, "Rate 100%", "fullwidth_percent", null
        );
        createUser(true, true, "Rate 100X", "percent_control", null);

        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("100％"),
                PageRequest.of(0, 10)
        ))).containsExactly(literalId);
    }

    @Test
    void fullwidthUnderscoreIsMatchedLiterallyAfterNormalization() {
        UUID viewerId = createUser(
                true, true, "Viewer", "fullwidth_under_viewer", null
        );
        UUID literalId = createUser(
                true, true, "under_score", "fullwidth_under", null
        );
        createUser(true, true, "underXscore", "under_control", null);

        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("under＿score"),
                PageRequest.of(0, 10)
        ))).containsExactly(literalId);
    }

    @Test
    void fullwidthReverseSolidusIsMatchedLiterallyAfterNormalization() {
        UUID viewerId = createUser(
                true, true, "Viewer", "fullwidth_slash_viewer", null
        );
        UUID literalId = createUser(
                true, true, "path\\name", "fullwidth_slash", null
        );
        createUser(true, true, "pathname", "slash_control", null);

        assertThat(ids(search(
                viewerId,
                inputNormalizer.normalize("path＼name"),
                PageRequest.of(0, 10)
        ))).containsExactly(literalId);
    }

    @Test
    void eligibilityAndBilateralBlocksAreFilteredBeforeProjection() {
        UUID viewerId = createUser(
                true, true, "Eligible Viewer", "filter_viewer", null
        );
        createUser(false, true, "Eligible Unverified", "filter_unverified", null);
        createUser(true, false, "Eligible Profileless", null, null);
        UUID outgoingId = createUser(
                true, true, "Eligible Outgoing", "filter_outgoing", null
        );
        UUID incomingId = createUser(
                true, true, "Eligible Incoming", "filter_incoming", null
        );
        UUID mutualId = createUser(
                true, true, "Eligible Mutual", "filter_mutual", null
        );
        UUID visibleId = createUser(
                true, true, "Eligible Visible", "filter_visible", null
        );
        UUID unrelatedId = createUser(
                true, true, "Unrelated", "filter_unrelated", null
        );
        insertBlock(viewerId, outgoingId);
        insertBlock(incomingId, viewerId);
        insertBlock(viewerId, mutualId);
        insertBlock(mutualId, viewerId);
        insertBlock(unrelatedId, visibleId);

        Slice<DiscoveryCandidate> result = search(
                viewerId,
                inputNormalizer.normalize("Eligible"),
                PageRequest.of(0, 20)
        );

        assertThat(ids(result)).containsExactly(visibleId);
    }

    @Test
    void orderingAndPaginationApplyAfterEligibilityFiltering() {
        UUID viewerId = createUser(
                true, true, "Viewer", "page_viewer", null
        );
        UUID exactId = createUser(
                true, true, "Other", "zeta", null
        );
        UUID firstDisplayId = createUser(
                true, true, "Zeta Match", "aaa_visible", null
        );
        UUID secondDisplayId = createUser(
                true, true, "Zeta Match", "bbb_visible", null
        );
        UUID thirdDisplayId = createUser(
                true, true, "Zeta Match", "ddd_visible", null
        );
        createUser(false, true, "Zeta Match", "aab_hidden", null);
        UUID blockedId = createUser(
                true, true, "Zeta Match", "ccc_hidden", null
        );
        insertBlock(viewerId, blockedId);
        UserSearchCriteria criteria = inputNormalizer.normalize("zeta");

        Slice<DiscoveryCandidate> firstPage = search(
                viewerId,
                criteria,
                PageRequest.of(0, 2)
        );
        Slice<DiscoveryCandidate> secondPage = search(
                viewerId,
                criteria,
                PageRequest.of(1, 2)
        );

        assertThat(ids(firstPage)).containsExactly(exactId, firstDisplayId);
        assertThat(firstPage.hasNext()).isTrue();
        assertThat(ids(secondPage))
                .containsExactly(secondDisplayId, thirdDisplayId);
        assertThat(secondPage.hasNext()).isFalse();
    }

    @Test
    void exactSizeFinalAndEmptySlicesHaveCorrectMetadata() {
        UUID viewerId = createUser(
                true, true, "Viewer", "slice_viewer", null
        );
        UUID firstId = createUser(
                true, true, "Slice Match", "slice_a", null
        );
        UUID secondId = createUser(
                true, true, "Slice Match", "slice_b", null
        );
        UserSearchCriteria criteria = inputNormalizer.normalize("Slice Match");

        Slice<DiscoveryCandidate> exactSize = search(
                viewerId,
                criteria,
                PageRequest.of(0, 2)
        );
        Slice<DiscoveryCandidate> empty = search(
                viewerId,
                criteria,
                PageRequest.of(1, 2)
        );

        assertThat(ids(exactSize)).containsExactly(firstId, secondId);
        assertThat(exactSize.hasNext()).isFalse();
        assertThat(empty).isEmpty();
        assertThat(empty.hasNext()).isFalse();
    }

    @Test
    void projectionUsesOneStatementAndLoadsNoManagedEntities() {
        UUID viewerId = createUser(
                true, true, "Viewer", "projection_viewer", null
        );
        UUID firstId = createUser(
                true, true, "Projection Match", "projection_a", null
        );
        UUID secondId = createUser(
                true,
                true,
                "Projection Match",
                "projection_b",
                "avatars/second"
        );
        Statistics statistics = statistics();
        statistics.clear();

        Slice<DiscoveryCandidate> result = transactionTemplate.execute(status -> {
            entityManager.clear();
            Slice<DiscoveryCandidate> candidates = userRepository
                    .searchCandidates(
                            viewerId,
                            inputNormalizer.normalize("Projection Match"),
                            PageRequest.of(0, 10)
                    );
            Session session = entityManager.unwrap(Session.class);
            assertThat(session.getStatistics().getEntityCount()).isZero();
            return candidates;
        });

        assertThat(result).isNotNull();
        assertThat(result.getContent()).containsExactly(
                new DiscoveryCandidate(
                        firstId,
                        "projection_a",
                        "Projection Match",
                        null
                ),
                new DiscoveryCandidate(
                        secondId,
                        "projection_b",
                        "Projection Match",
                        "avatars/second"
                )
        );
        assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
        assertThat(statistics.getEntityLoadCount()).isZero();
        assertThat(statistics.getEntityFetchCount()).isZero();
    }

    @Test
    void paginationValidationRejectsInvalidValuesAndAcceptsBoundaries() {
        UUID viewerId = createUser(
                true, true, "Viewer", "validation_viewer", null
        );
        UserSearchCriteria criteria = inputNormalizer.normalize("Viewer");

        assertInvalid(() -> userRepository.searchCandidates(
                viewerId,
                criteria,
                null
        ));
        assertInvalid(() -> search(
                viewerId,
                criteria,
                Pageable.unpaged()
        ));
        assertInvalid(() -> search(
                viewerId,
                criteria,
                PageRequest.of(0, 10, Sort.by("username"))
        ));
        assertInvalid(() -> search(
                viewerId,
                criteria,
                PageRequest.of(0, 51)
        ));
        assertInvalid(() -> search(
                viewerId,
                criteria,
                pageable(0, 0)
        ));
        assertInvalid(() -> search(
                viewerId,
                criteria,
                pageable(10, -1)
        ));
        assertInvalid(() -> search(
                viewerId,
                criteria,
                pageable(10, 10_001)
        ));

        assertThat(search(
                viewerId,
                criteria,
                pageable(50, 10_000)
        )).isEmpty();
    }

    private Slice<DiscoveryCandidate> search(
            UUID viewerId,
            UserSearchCriteria criteria,
            Pageable pageable
    ) {
        return transactionTemplate.execute(status ->
                userRepository.searchCandidates(viewerId, criteria, pageable)
        );
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username,
            String avatarObjectKey
    ) {
        return createUser(
                verified,
                onboarded,
                displayName,
                username,
                avatarObjectKey,
                UUID.randomUUID() + "@example.com"
        );
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username,
            String avatarObjectKey,
            String email
    ) {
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
                .param("email", email)
                .param("passwordHash", "synthetic-password-hash")
                .param("displayName", displayName)
                .param(
                        "verifiedAt",
                        verified ? utc(CREATED_AT) : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .param("createdAt", utc(CREATED_AT))
                .param("updatedAt", utc(CREATED_AT))
                .update();
        if (onboarded) {
            jdbcClient.sql("""
                    INSERT INTO user_profiles (
                        user_id, username, avatar_object_key,
                        created_at, updated_at
                    ) VALUES (
                        :userId, :username, :avatarObjectKey,
                        :createdAt, :updatedAt
                    )
                    """)
                    .param("userId", userId)
                    .param("username", username)
                    .param("avatarObjectKey", avatarObjectKey)
                    .param("createdAt", utc(CREATED_AT))
                    .param("updatedAt", utc(CREATED_AT))
                    .update();
        }
        createdUserIds.add(userId);
        return userId;
    }

    private void insertBlock(UUID blockerId, UUID blockedId) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", utc(CREATED_AT))
                .update();
    }

    private Pageable pageable(int size, long offset) {
        Pageable pageable = mock(Pageable.class);
        when(pageable.isUnpaged()).thenReturn(false);
        when(pageable.getSort()).thenReturn(Sort.unsorted());
        when(pageable.getPageSize()).thenReturn(size);
        when(pageable.getOffset()).thenReturn(offset);
        return pageable;
    }

    private void assertInvalid(ThrowingCall operation) {
        assertThatThrownBy(operation::invoke)
                .isInstanceOfAny(
                        IllegalArgumentException.class,
                        NullPointerException.class,
                        InvalidDataAccessApiUsageException.class
                );
    }

    private Statistics statistics() {
        return entityManagerFactory.unwrap(SessionFactory.class)
                .getStatistics();
    }

    private List<UUID> ids(Slice<DiscoveryCandidate> candidates) {
        return candidates.getContent().stream()
                .map(DiscoveryCandidate::userId)
                .toList();
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
