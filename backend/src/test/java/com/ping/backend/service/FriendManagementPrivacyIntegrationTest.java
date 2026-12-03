package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.service.model.FriendSummary;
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
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class FriendManagementPrivacyIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant BASE_TIME = Instant.parse(
            "2026-02-05T00:00:00.123456Z"
    );

    @Autowired
    private FriendManagementQueryService queryService;

    @Autowired
    private FriendManagementService managementService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoSpyBean
    private FriendshipRepository friendshipRepository;

    @MockitoSpyBean
    private UserProfileRepository userProfileRepository;

    private TransactionTemplate transactionTemplate;

    private final List<UUID> createdUserIds = new ArrayList<>();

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
    void visibilityMatrix_ownerFriendAndStrangerBehaveAsApproved() {
        UUID ownerId = createUser(true, true, "Owner", "matrix_owner");
        UUID friendId = createUser(
                true, true, "Friend", "matrix_friend"
        );
        UUID otherMemberId = createUser(
                true, true, "Other", "matrix_other"
        );
        UUID strangerId = createUser(
                true, true, "Stranger", "matrix_stranger"
        );
        insertFriendship(ownerId, friendId, BASE_TIME.plusSeconds(2));
        insertFriendship(ownerId, otherMemberId, BASE_TIME.plusSeconds(1));

        assertThat(friendIds(queryService.getFriendList(
                ownerId, ownerId, PageRequest.of(0, 10)
        ))).containsExactly(friendId, otherMemberId);
        assertInaccessible(() -> queryService.getFriendList(
                friendId, ownerId, PageRequest.of(0, 10)
        ));

        managementService.updateFriendListVisibility(
                ownerId,
                FriendListVisibility.FRIENDS_ONLY
        );

        assertThat(friendIds(queryService.getFriendList(
                friendId, ownerId, PageRequest.of(0, 10)
        ))).containsExactly(friendId, otherMemberId);
        assertInaccessible(() -> queryService.getFriendList(
                strangerId, ownerId, PageRequest.of(0, 10)
        ));

        managementService.updateFriendListVisibility(
                ownerId,
                FriendListVisibility.PUBLIC
        );

        assertThat(friendIds(queryService.getFriendList(
                strangerId, ownerId, PageRequest.of(0, 10)
        ))).containsExactly(friendId, otherMemberId);
    }

    @Test
    void viewerOwnerBlockEitherDirectionOverridesThirdPartyAccess() {
        UUID ownerId = createUser(true, true, "Owner", "block_owner");
        UUID firstViewerId = createUser(
                true, true, "First Viewer", "block_viewer_a"
        );
        UUID secondViewerId = createUser(
                true, true, "Second Viewer", "block_viewer_b"
        );
        setVisibility(ownerId, FriendListVisibility.PUBLIC);
        insertBlock(firstViewerId, ownerId, BASE_TIME);
        insertBlock(ownerId, secondViewerId, BASE_TIME);

        assertInaccessible(() -> queryService.getFriendList(
                firstViewerId, ownerId, PageRequest.of(0, 10)
        ));
        assertInaccessible(() -> queryService.getFriendList(
                secondViewerId, ownerId, PageRequest.of(0, 10)
        ));
        assertThat(queryService.getFriendCount(firstViewerId, ownerId))
                .isEmpty();
        assertThat(queryService.getFriendCount(secondViewerId, ownerId))
                .isEmpty();
    }

    @Test
    void memberFilteringOccursBeforePaginationAndMatchesFilteredCount() {
        UUID ownerId = createUser(true, true, "Owner", "filter_owner");
        UUID viewerId = createUser(
                true, true, "Viewer", "filter_viewer"
        );
        UUID hiddenNewestId = createUser(
                true, true, "Hidden A", "filter_hidden_a"
        );
        UUID firstVisibleId = createUser(
                true, true, "Visible A", "filter_visible_a"
        );
        UUID hiddenMiddleId = createUser(
                true, true, "Hidden B", "filter_hidden_b"
        );
        UUID secondVisibleId = createUser(
                true, true, "Visible B", "filter_visible_b"
        );
        UUID missingProfileId = createUser(
                true, false, "Missing Profile", null
        );
        setVisibility(ownerId, FriendListVisibility.FRIENDS_ONLY);
        insertFriendship(ownerId, viewerId, BASE_TIME.plusSeconds(6));
        insertFriendship(ownerId, hiddenNewestId, BASE_TIME.plusSeconds(5));
        insertFriendship(ownerId, firstVisibleId, BASE_TIME.plusSeconds(4));
        insertFriendship(ownerId, hiddenMiddleId, BASE_TIME.plusSeconds(3));
        insertFriendship(ownerId, secondVisibleId, BASE_TIME.plusSeconds(2));
        insertFriendship(ownerId, missingProfileId, BASE_TIME.plusSeconds(1));
        insertBlock(viewerId, hiddenNewestId, BASE_TIME);
        insertBlock(hiddenMiddleId, viewerId, BASE_TIME);

        Slice<FriendSummary> first = queryService.getFriendList(
                viewerId, ownerId, PageRequest.of(0, 2)
        );
        Slice<FriendSummary> second = queryService.getFriendList(
                viewerId, ownerId, PageRequest.of(1, 2)
        );
        OptionalLong count = queryService.getFriendCount(
                viewerId,
                ownerId
        );

        assertThat(friendIds(first))
                .containsExactly(viewerId, firstVisibleId);
        assertThat(first.hasNext()).isTrue();
        assertThat(friendIds(second)).containsExactly(secondVisibleId);
        assertThat(second.hasNext()).isFalse();
        assertThat(count).hasValue(3L);
        assertThat(Stream.concat(
                friendIds(first).stream(),
                friendIds(second).stream()
        ).distinct().count()).isEqualTo(count.orElseThrow());
    }

    @Test
    void countAuthorization_isIndependentFromListVisibility() {
        UUID ownerId = createUser(true, true, "Owner", "count_owner");
        UUID friendId = createUser(
                true, true, "Friend", "count_friend"
        );
        UUID visibleMemberId = createUser(
                true, true, "Visible", "count_visible"
        );
        UUID missingProfileId = createUser(
                true, false, "Missing Profile", null
        );
        UUID strangerId = createUser(
                true, true, "Stranger", "count_stranger"
        );
        insertFriendship(ownerId, friendId, BASE_TIME.plusSeconds(3));
        insertFriendship(ownerId, visibleMemberId, BASE_TIME.plusSeconds(2));
        insertFriendship(ownerId, missingProfileId, BASE_TIME.plusSeconds(1));

        assertInaccessible(() -> queryService.getFriendList(
                friendId, ownerId, PageRequest.of(0, 10)
        ));
        assertThat(queryService.getFriendCount(friendId, ownerId))
                .hasValue(2L);
        assertThat(queryService.getFriendCount(ownerId, ownerId))
                .hasValue(3L);

        setVisibility(ownerId, FriendListVisibility.PUBLIC);
        assertThat(queryService.getFriendList(
                strangerId, ownerId, PageRequest.of(0, 10)
        ).getNumberOfElements()).isEqualTo(2);
        assertThat(queryService.getFriendCount(strangerId, ownerId))
                .isEmpty();
    }

    @Test
    void visibilityUpdate_commitsAndNoOpPreservesUpdatedAt() {
        UUID actorId = createUser(
                true, true, "Actor", "visibility_actor"
        );
        ProfileState before = profileState(actorId);

        managementService.updateFriendListVisibility(
                actorId,
                FriendListVisibility.PUBLIC
        );
        ProfileState updated = profileState(actorId);

        assertThat(updated.visibility())
                .isEqualTo(FriendListVisibility.PUBLIC.name());
        assertThat(updated.updatedAt()).isAfter(before.updatedAt());
        assertThat(updated.updatedAt().getNano() % 1_000).isZero();

        managementService.updateFriendListVisibility(
                actorId,
                FriendListVisibility.PUBLIC
        );

        assertThat(profileState(actorId)).isEqualTo(updated);
    }

    @Test
    void queryTransactionsRejectIncompatibleCallerAndAcceptCompatibleOne() {
        UUID actorId = createUser(
                true, true, "Actor", "transaction_actor"
        );
        transactionTemplate.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        transactionTemplate.setReadOnly(true);

        assertThatThrownBy(() -> transactionTemplate.execute(status ->
                queryService.getFriendList(
                        actorId,
                        actorId,
                        PageRequest.of(0, 10)
                )))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("REPEATABLE_READ");

        transactionTemplate.setIsolationLevel(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        Slice<FriendSummary> result = transactionTemplate.execute(status ->
                queryService.getFriendList(
                        actorId,
                        actorId,
                        PageRequest.of(0, 10)
                ));
        assertThat(result).isNotNull().isEmpty();
    }

    @Test
    void thirdPartyListStatementCountIsBoundedAndRunsNoCountQuery() {
        UUID ownerId = createUser(true, true, "Owner", "stats_owner");
        UUID viewerId = createUser(
                true, true, "Viewer", "stats_viewer"
        );
        setVisibility(ownerId, FriendListVisibility.PUBLIC);
        for (int index = 0; index < 6; index++) {
            UUID memberId = createUser(
                    true,
                    true,
                    "Member " + index,
                    "stats_member_" + index
            );
            insertFriendship(
                    ownerId,
                    memberId,
                    BASE_TIME.plusSeconds(index)
            );
        }
        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();

        statistics.clear();
        queryService.getFriendList(
                viewerId, ownerId, PageRequest.of(0, 1)
        );
        long smallPageStatements = statistics.getPrepareStatementCount();
        statistics.clear();
        queryService.getFriendList(
                viewerId, ownerId, PageRequest.of(0, 6)
        );
        long largePageStatements = statistics.getPrepareStatementCount();

        assertThat(smallPageStatements).isEqualTo(8L);
        assertThat(largePageStatements).isEqualTo(smallPageStatements);
    }

    @Test
    void runtimeTransactionsUseApprovedReadAndWriteProtocols() {
        UUID ownerId = createUser(
                true, true, "Owner", "protocol_owner"
        );
        UUID viewerId = createUser(
                true, true, "Viewer", "protocol_viewer"
        );
        setVisibility(ownerId, FriendListVisibility.PUBLIC);
        AtomicBoolean readOnly = new AtomicBoolean();
        AtomicReference<Integer> readIsolation = new AtomicReference<>();
        AtomicReference<String> databaseReadOnly = new AtomicReference<>();
        AtomicReference<String> databaseReadIsolation =
                new AtomicReference<>();
        doAnswer(invocation -> {
            readOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            readIsolation.set(TransactionSynchronizationManager
                    .getCurrentTransactionIsolationLevel());
            databaseReadOnly.set(currentSetting("transaction_read_only"));
            databaseReadIsolation.set(currentSetting(
                    "transaction_isolation"
            ));
            Pageable pageable = invocation.getArgument(2);
            return new SliceImpl<UUID>(List.of(), pageable, false);
        }).when(friendshipRepository).findVisibleActiveFriendUserIds(
                eq(ownerId), eq(viewerId), any(Pageable.class)
        );

        queryService.getFriendList(
                viewerId, ownerId, PageRequest.of(0, 10)
        );

        assertThat(readOnly).isTrue();
        assertThat(readIsolation).hasValue(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        assertThat(databaseReadOnly).hasValue("on");
        assertThat(databaseReadIsolation).hasValue("repeatable read");

        AtomicBoolean writeReadOnly = new AtomicBoolean(true);
        AtomicReference<Integer> writeIsolation = new AtomicReference<>();
        AtomicReference<String> databaseWriteIsolation =
                new AtomicReference<>();
        doAnswer(invocation -> {
            writeReadOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            writeIsolation.set(TransactionSynchronizationManager
                    .getCurrentTransactionIsolationLevel());
            databaseWriteIsolation.set(currentSetting(
                    "transaction_isolation"
            ));
            return userProfileRepository.findById(ownerId);
        }).when(userProfileRepository).findByIdForUpdate(ownerId);

        managementService.updateFriendListVisibility(
                ownerId,
                FriendListVisibility.FRIENDS_ONLY
        );

        assertThat(writeReadOnly).isFalse();
        assertThat(writeIsolation).hasValue(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        assertThat(databaseWriteIsolation).hasValue("read committed");
        assertThat(profileState(ownerId).visibility())
                .isEqualTo(FriendListVisibility.FRIENDS_ONLY.name());
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username
    ) {
        UUID userId = UUID.randomUUID();
        OffsetDateTime createdAt = BASE_TIME.minusSeconds(60)
                .atOffset(ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    created_at, updated_at, email_verified_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :createdAt, :createdAt, :verifiedAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", displayName)
                .param("createdAt", createdAt)
                .param(
                        "verifiedAt",
                        verified ? createdAt : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .update();
        if (onboarded) {
            jdbcClient.sql("""
                    INSERT INTO user_profiles (
                        user_id, username, created_at, updated_at
                    ) VALUES (
                        :userId, :username, :createdAt, :createdAt
                    )
                    """)
                    .param("userId", userId)
                    .param("username", username)
                    .param("createdAt", createdAt)
                    .update();
        }
        createdUserIds.add(userId);
        return userId;
    }

    private void insertFriendship(
            UUID firstId,
            UUID secondId,
            Instant createdAt
    ) {
        UserPair pair = UserPair.of(firstId, secondId);
        jdbcClient.sql("""
                INSERT INTO friendships (
                    id, user_low_id, user_high_id, created_at
                ) VALUES (:id, :lowId, :highId, :createdAt)
                """)
                .param("id", UUID.randomUUID())
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .param("createdAt", createdAt.atOffset(ZoneOffset.UTC))
                .update();
    }

    private void insertBlock(
            UUID blockerId,
            UUID blockedId,
            Instant createdAt
    ) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blockerId, :blockedId, :createdAt)
                """)
                .param("blockerId", blockerId)
                .param("blockedId", blockedId)
                .param("createdAt", createdAt.atOffset(ZoneOffset.UTC))
                .update();
    }

    private void setVisibility(
            UUID userId,
            FriendListVisibility visibility
    ) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET friend_list_visibility = :visibility
                WHERE user_id = :userId
                """)
                .param("visibility", visibility.name())
                .param("userId", userId)
                .update();
    }

    private ProfileState profileState(UUID userId) {
        return jdbcClient.sql("""
                SELECT friend_list_visibility, updated_at
                FROM user_profiles
                WHERE user_id = :userId
                """)
                .param("userId", userId)
                .query((row, rowNumber) -> new ProfileState(
                        row.getString("friend_list_visibility"),
                        row.getObject("updated_at", OffsetDateTime.class)
                                .toInstant()
                ))
                .single();
    }

    private String currentSetting(String settingName) {
        return jdbcClient.sql("SELECT current_setting(:settingName)")
                .param("settingName", settingName)
                .query(String.class)
                .single();
    }

    private List<UUID> friendIds(Slice<FriendSummary> slice) {
        return slice.getContent().stream()
                .map(FriendSummary::userId)
                .toList();
    }

    private void assertInaccessible(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendManagementException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        FriendManagementFailureReason
                                                .FRIEND_LIST_NOT_ACCESSIBLE
                                )
                );
    }

    private record ProfileState(String visibility, Instant updatedAt) {
    }
}
