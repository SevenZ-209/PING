package com.ping.backend.service;

import com.ping.backend.exception.UserDiscoveryException;
import com.ping.backend.exception.UserDiscoveryFailureReason;
import com.ping.backend.service.model.DiscoveryResult;
import com.ping.backend.service.model.RelationshipContext;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class UserDiscoveryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant NOW =
            Instant.parse("2026-12-04T01:00:00.123456Z");

    @Autowired
    private UserDiscoveryService discoveryService;
    @Autowired
    private FriendRequestService friendRequestService;
    @Autowired
    private FriendManagementService friendManagementService;
    @Autowired
    private JdbcClient jdbcClient;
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
    void searchUsers_enforcesViewerEligibilityIncludingEmptyQueries() {
        UUID missingId = UUID.randomUUID();
        UUID unverifiedId = createUser(
                false,
                true,
                "Unverified",
                "unverified_viewer",
                null
        );
        UUID incompleteId = createUser(
                true,
                false,
                "Incomplete",
                null,
                null
        );

        assertIneligible(missingId, "match");
        assertIneligible(unverifiedId, "match");
        assertIneligible(incompleteId, "");
    }

    @Test
    void searchUsers_preservesSearchPrivacyRankingAndProjection() {
        UUID viewerId = createUser(
                true, true, "Viewer", "privacy_viewer", null
        );
        UUID exactId = createUser(
                true,
                true,
                "Other",
                "discover",
                "avatars/exact"
        );
        UUID visibleId = createUser(
                true,
                true,
                "Discover Nguyễn Đỗ",
                "aaa_visible",
                null
        );
        UUID blockedId = createUser(
                true, true, "Discover Blocked", "blocked_match", null
        );
        createUser(
                false, true, "Discover Unverified", "unverified_match", null
        );
        createUser(
                true, false, "Discover Profileless", null, null
        );
        UUID thirdPartyId = createUser(
                true, true, "Third Party", "third_party", null
        );
        insertBlock(viewerId, blockedId);
        insertBlock(thirdPartyId, visibleId);

        Slice<DiscoveryResult> result = discoveryService.searchUsers(
                viewerId,
                "discover",
                PageRequest.of(0, 10)
        );

        assertThat(result.getContent())
                .extracting(DiscoveryResult::userId)
                .containsExactly(exactId, visibleId);
        assertThat(result.getContent().get(0))
                .isEqualTo(new DiscoveryResult(
                        exactId,
                        "discover",
                        "Other",
                        "avatars/exact",
                        RelationshipContext.NONE
                ));
        assertThat(discoveryService.searchUsers(
                viewerId,
                "nguyen do",
                PageRequest.of(0, 10)
        ).getContent()).extracting(DiscoveryResult::userId)
                .containsExactly(visibleId);
    }

    @Test
    void searchUsers_mapsRelationshipLifecycleThroughProductionWorkflows() {
        UUID viewerId = createUser(
                true, true, "Viewer", "lifecycle_viewer", null
        );
        UUID candidateId = createUser(
                true, true, "Lifecycle Person", "lifecycle_target", null
        );

        assertContext(viewerId, "@lifecycle_target", RelationshipContext.NONE);
        UUID requestId = friendRequestService.send(viewerId, candidateId);
        assertContext(
                viewerId,
                "@lifecycle_target",
                RelationshipContext.OUTGOING_PENDING
        );
        assertContext(
                candidateId,
                "@lifecycle_viewer",
                RelationshipContext.INCOMING_PENDING
        );
        friendRequestService.accept(candidateId, requestId);
        assertContext(
                viewerId,
                "@lifecycle_target",
                RelationshipContext.FRIEND
        );
        friendManagementService.unfriend(viewerId, candidateId);
        assertContext(viewerId, "@lifecycle_target", RelationshipContext.NONE);

        UUID cancelId = createUser(
                true, true, "Cancel Person", "cancel_target", null
        );
        UUID cancelRequest = friendRequestService.send(viewerId, cancelId);
        friendRequestService.cancel(viewerId, cancelRequest);
        assertContext(viewerId, "@cancel_target", RelationshipContext.NONE);

        UUID declineId = createUser(
                true, true, "Decline Person", "decline_target", null
        );
        UUID declineRequest = friendRequestService.send(viewerId, declineId);
        friendRequestService.decline(declineId, declineRequest);
        assertContext(viewerId, "@decline_target", RelationshipContext.NONE);

        UUID blockId = createUser(
                true, true, "Block Person", "block_target", null
        );
        UUID blockRequest = friendRequestService.send(viewerId, blockId);
        friendRequestService.accept(blockId, blockRequest);
        friendManagementService.block(viewerId, blockId);
        assertThat(search(viewerId, "@block_target")).isEmpty();
        friendManagementService.unblock(viewerId, blockId);
        assertContext(viewerId, "@block_target", RelationshipContext.NONE);
    }

    @Test
    void searchUsers_preservesExactFirstOrderingAndSliceLookahead() {
        UUID viewerId = createUser(
                true, true, "Viewer", "page_service_viewer", null
        );
        UUID exactId = createUser(
                true, true, "Other", "pagefind", null
        );
        UUID firstId = createUser(
                true, true, "Pagefind Match", "aaa_page", null
        );
        UUID secondId = createUser(
                true, true, "Pagefind Match", "bbb_page", null
        );

        Slice<DiscoveryResult> first = discoveryService.searchUsers(
                viewerId,
                "pagefind",
                PageRequest.of(0, 2)
        );
        Slice<DiscoveryResult> second = discoveryService.searchUsers(
                viewerId,
                "pagefind",
                PageRequest.of(1, 2)
        );

        assertThat(first.getContent()).extracting(DiscoveryResult::userId)
                .containsExactly(exactId, firstId);
        assertThat(first.hasNext()).isTrue();
        assertThat(second.getContent()).extracting(DiscoveryResult::userId)
                .containsExactly(secondId);
        assertThat(second.hasNext()).isFalse();
    }

    @Test
    void searchUsers_usesReadOnlyRepeatableReadAndRejectsWeakerCaller() {
        UUID viewerId = createUser(
                true, true, "Viewer", "transaction_viewer", null
        );
        transactionTemplate.setReadOnly(true);
        transactionTemplate.setIsolationLevel(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );

        List<String> settings = transactionTemplate.execute(status -> {
            discoveryService.searchUsers(
                    viewerId,
                    "",
                    PageRequest.of(0, 10)
            );
            return List.of(
                    jdbcClient.sql("SHOW transaction_read_only")
                            .query(String.class)
                            .single(),
                    jdbcClient.sql("SHOW transaction_isolation")
                            .query(String.class)
                            .single()
            );
        });

        assertThat(settings).containsExactly("on", "repeatable read");
        TransactionTemplate weaker = new TransactionTemplate(
                transactionManager
        );
        weaker.setReadOnly(true);
        weaker.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        assertThatThrownBy(() -> weaker.execute(status ->
                discoveryService.searchUsers(
                        viewerId,
                        "",
                        PageRequest.of(0, 10)
                )
        )).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void searchUsers_hasBoundedStatementsForOneAndSixResultPages() {
        UUID viewerId = createUser(
                true, true, "Viewer", "count_viewer", null
        );
        for (int index = 0; index < 6; index++) {
            createUser(
                    true,
                    true,
                    "Statement Match",
                    "statement_" + index,
                    null
            );
        }
        Statistics statistics = statistics();

        statistics.clear();
        Slice<DiscoveryResult> one = discoveryService.searchUsers(
                viewerId,
                "Statement Match",
                PageRequest.of(0, 1)
        );
        long oneResultStatements = statistics.getPrepareStatementCount();

        statistics.clear();
        Slice<DiscoveryResult> six = discoveryService.searchUsers(
                viewerId,
                "Statement Match",
                PageRequest.of(0, 6)
        );
        long sixResultStatements = statistics.getPrepareStatementCount();

        assertThat(one.getContent()).hasSize(1);
        assertThat(one.hasNext()).isTrue();
        assertThat(six.getContent()).hasSize(6);
        assertThat(six.hasNext()).isFalse();
        assertThat(oneResultStatements).isEqualTo(5);
        assertThat(sixResultStatements).isEqualTo(5);
    }

    @Test
    void searchUsers_emptyCriteriaAndEmptyResultsSkipUnneededQueries() {
        UUID viewerId = createUser(
                true, true, "Viewer", "empty_count_viewer", null
        );
        Statistics statistics = statistics();

        statistics.clear();
        assertThat(discoveryService.searchUsers(
                viewerId,
                "",
                PageRequest.of(0, 10)
        )).isEmpty();
        long emptyCriteriaStatements = statistics.getPrepareStatementCount();

        statistics.clear();
        assertThat(discoveryService.searchUsers(
                viewerId,
                "absent result",
                PageRequest.of(0, 10)
        )).isEmpty();
        long emptyResultStatements = statistics.getPrepareStatementCount();

        assertThat(emptyCriteriaStatements).isEqualTo(2);
        assertThat(emptyResultStatements).isEqualTo(3);
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username,
            String avatarObjectKey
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
                .param("email", userId + "@example.com")
                .param("passwordHash", "synthetic-password-hash")
                .param("displayName", displayName)
                .param(
                        "verifiedAt",
                        verified ? utc(NOW) : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .param("createdAt", utc(NOW))
                .param("updatedAt", utc(NOW))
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
                    .param("createdAt", utc(NOW))
                    .param("updatedAt", utc(NOW))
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
                .param("createdAt", utc(NOW))
                .update();
    }

    private List<DiscoveryResult> search(UUID viewerId, String query) {
        return discoveryService.searchUsers(
                viewerId,
                query,
                PageRequest.of(0, 10)
        ).getContent();
    }

    private void assertContext(
            UUID viewerId,
            String query,
            RelationshipContext expected
    ) {
        assertThat(search(viewerId, query))
                .singleElement()
                .extracting(DiscoveryResult::relationshipContext)
                .isEqualTo(expected);
    }

    private void assertIneligible(UUID viewerId, String query) {
        assertThatThrownBy(() -> discoveryService.searchUsers(
                viewerId,
                query,
                PageRequest.of(0, 10)
        )).isInstanceOfSatisfying(
                UserDiscoveryException.class,
                failure -> assertThat(failure.getReason()).isEqualTo(
                        UserDiscoveryFailureReason.ACTOR_NOT_ELIGIBLE
                )
        );
    }

    private Statistics statistics() {
        return entityManagerFactory.unwrap(SessionFactory.class)
                .getStatistics();
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
