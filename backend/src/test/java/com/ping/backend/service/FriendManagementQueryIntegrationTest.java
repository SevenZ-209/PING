package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.BlockedUserSummary;
import com.ping.backend.service.model.FriendSummary;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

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
class FriendManagementQueryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant BASE_TIME = Instant.parse(
            "2026-02-04T00:00:00.123456Z"
    );

    @Autowired
    private FriendManagementQueryService queryService;

    @Autowired
    private FriendRequestService friendRequestService;

    @Autowired
    private FriendManagementService managementService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @MockitoSpyBean
    private FriendshipRepository friendshipRepository;

    @MockitoSpyBean
    private UserBlockRepository userBlockRepository;

    private final List<UUID> createdUserIds = new ArrayList<>();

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
    void friendLifecycle_sendAcceptAndUnfriendChangesOwnList() {
        UUID actorId = createUser(true, true, "Actor", "actor_user");
        UUID friendId = createUser(
                true, true, "Friend Display", "friend_user"
        );
        setAvatar(friendId, "avatars/friend");

        UUID requestId = friendRequestService.send(actorId, friendId);
        friendRequestService.accept(friendId, requestId);

        assertThat(queryService.getOwnFriends(
                actorId, PageRequest.of(0, 10)
        ).getContent()).containsExactly(new FriendSummary(
                friendId,
                "friend_user",
                "Friend Display",
                "avatars/friend"
        ));

        managementService.unfriend(actorId, friendId);

        assertThat(queryService.getOwnFriends(
                actorId, PageRequest.of(0, 10)
        )).isEmpty();
    }

    @Test
    void blockAndUnblockMoveFriendToOwnBlockedListWithoutRestoration() {
        UUID actorId = createUser(true, true, "Actor", "block_actor");
        UUID friendId = createUser(
                true, true, "Blocked Friend", "blocked_friend"
        );
        UUID requestId = friendRequestService.send(actorId, friendId);
        friendRequestService.accept(friendId, requestId);

        managementService.block(actorId, friendId);

        assertThat(queryService.getOwnFriends(
                actorId, PageRequest.of(0, 10)
        )).isEmpty();
        assertThat(queryService.getOwnBlockedUsers(
                actorId, PageRequest.of(0, 10)
        ).getContent()).containsExactly(new BlockedUserSummary(
                friendId,
                "blocked_friend",
                "Blocked Friend",
                null
        ));

        managementService.unblock(actorId, friendId);

        assertThat(queryService.getOwnBlockedUsers(
                actorId, PageRequest.of(0, 10)
        )).isEmpty();
        assertThat(queryService.getOwnFriends(
                actorId, PageRequest.of(0, 10)
        )).isEmpty();
        assertThat(activeFriendshipCount(actorId, friendId)).isZero();
    }

    @Test
    void friendList_filtersMissingProfilesBeforePageAndPreservesOrdering() {
        UUID ownerId = createUser(
                true,
                true,
                "Owner",
                "ordered_owner",
                UUID.fromString("80000000-0000-0000-0000-000000000080")
        );
        UUID lowerId = createUser(
                true,
                true,
                "Lower",
                "ordered_lower",
                UUID.fromString("00000000-0000-0000-0000-000000000080")
        );
        UUID missingProfileId = createUser(
                true, false, "Missing Profile", null
        );
        UUID tiedFirstId = createUser(
                true, true, "Tied First", "tied_first"
        );
        UUID tiedSecondId = createUser(
                true, true, "Tied Second", "tied_second"
        );
        UUID oldestId = createUser(
                true, true, "Oldest", "oldest_friend"
        );
        insertFriendship(uuid(91), ownerId, lowerId,
                BASE_TIME.plusSeconds(4));
        insertFriendship(uuid(92), ownerId, missingProfileId,
                BASE_TIME.plusSeconds(3));
        insertFriendship(uuid(93), ownerId, tiedFirstId,
                BASE_TIME.plusSeconds(2));
        insertFriendship(uuid(94), ownerId, tiedSecondId,
                BASE_TIME.plusSeconds(2));
        insertFriendship(uuid(95), ownerId, oldestId, BASE_TIME);

        Slice<FriendSummary> first = queryService.getOwnFriends(
                ownerId, PageRequest.of(0, 2)
        );
        Slice<FriendSummary> second = queryService.getOwnFriends(
                ownerId, PageRequest.of(1, 2)
        );

        assertThat(first.getContent())
                .extracting(FriendSummary::userId)
                .containsExactly(lowerId, tiedFirstId);
        assertThat(first.hasNext()).isTrue();
        assertThat(second.getContent())
                .extracting(FriendSummary::userId)
                .containsExactly(tiedSecondId, oldestId);
        assertThat(second.hasNext()).isFalse();
    }

    @Test
    void blockedList_isOutgoingDirectionalAndKeepsMissingProfileAccount() {
        UUID actorId = createUser(false, false, "Actor", null);
        UUID noProfileId = createUser(
                false, false, "No Profile", null
        );
        UUID profiledId = createUser(
                false, true, "Profiled", "profiled_blocked"
        );
        UUID incomingOnlyId = createUser(
                false, true, "Incoming", "incoming_only"
        );
        insertBlock(actorId, noProfileId, BASE_TIME.plusSeconds(3));
        insertBlock(actorId, profiledId, BASE_TIME.plusSeconds(2));
        insertBlock(profiledId, actorId, BASE_TIME.plusSeconds(1));
        insertBlock(incomingOnlyId, actorId, BASE_TIME);

        Slice<BlockedUserSummary> result = queryService
                .getOwnBlockedUsers(actorId, PageRequest.of(0, 10));

        assertThat(result.getContent()).containsExactly(
                new BlockedUserSummary(
                        noProfileId, null, "No Profile", null
                ),
                new BlockedUserSummary(
                        profiledId,
                        "profiled_blocked",
                        "Profiled",
                        null
                )
        );
    }

    @Test
    void eligibilityDiffersBetweenFriendAndBlockedLists() {
        UUID unverifiedOnboardedId = createUser(
                false, true, "Unverified", "unverified_actor"
        );
        UUID verifiedNotOnboardedId = createUser(
                true, false, "Not Onboarded", null
        );
        UUID missingId = UUID.randomUUID();

        assertIneligible(() -> queryService.getOwnFriends(
                unverifiedOnboardedId, PageRequest.of(0, 10)
        ));
        assertIneligible(() -> queryService.getOwnFriends(
                verifiedNotOnboardedId, PageRequest.of(0, 10)
        ));
        assertThat(queryService.getOwnBlockedUsers(
                unverifiedOnboardedId, PageRequest.of(0, 10)
        )).isEmpty();
        assertThat(queryService.getOwnBlockedUsers(
                verifiedNotOnboardedId, PageRequest.of(0, 10)
        )).isEmpty();
        assertIneligible(() -> queryService.getOwnBlockedUsers(
                missingId, PageRequest.of(0, 10)
        ));
    }

    @Test
    void queryEntryPointsUseReadOnlyRepeatableReadTransactions() {
        UUID friendActorId = createUser(
                true, true, "Friend Actor", "tx_friend_actor"
        );
        UUID blockActorId = createUser(
                false, false, "Block Actor", null
        );
        AtomicBoolean friendReadOnly = new AtomicBoolean();
        AtomicBoolean blockReadOnly = new AtomicBoolean();
        AtomicReference<String> friendIsolation = new AtomicReference<>();
        AtomicReference<String> blockIsolation = new AtomicReference<>();
        AtomicReference<String> friendDatabaseReadOnly =
                new AtomicReference<>();
        AtomicReference<String> blockDatabaseReadOnly =
                new AtomicReference<>();
        doAnswer(invocation -> {
            friendReadOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            friendIsolation.set(currentIsolation());
            friendDatabaseReadOnly.set(currentDatabaseReadOnly());
            Pageable pageable = invocation.getArgument(1);
            return new org.springframework.data.domain.SliceImpl<UUID>(
                    List.of(), pageable, false
            );
        }).when(friendshipRepository)
                .findActiveFriendUserIdsWithProfile(
                        eq(friendActorId), any(Pageable.class)
                );
        doAnswer(invocation -> {
            blockReadOnly.set(TransactionSynchronizationManager
                    .isCurrentTransactionReadOnly());
            blockIsolation.set(currentIsolation());
            blockDatabaseReadOnly.set(currentDatabaseReadOnly());
            Pageable pageable = invocation.getArgument(1);
            return new org.springframework.data.domain.SliceImpl<UUID>(
                    List.of(), pageable, false
            );
        }).when(userBlockRepository).findBlockedUserIds(
                eq(blockActorId), any(Pageable.class)
        );

        queryService.getOwnFriends(friendActorId, PageRequest.of(0, 10));
        queryService.getOwnBlockedUsers(
                blockActorId, PageRequest.of(0, 10)
        );

        assertThat(friendReadOnly).isTrue();
        assertThat(blockReadOnly).isTrue();
        assertThat(friendIsolation).hasValue("repeatable read");
        assertThat(blockIsolation).hasValue("repeatable read");
        assertThat(friendDatabaseReadOnly).hasValue("on");
        assertThat(blockDatabaseReadOnly).hasValue("on");
    }

    @Test
    void batchEnrichmentStatementCountsRemainBoundedAsPageSizeGrows() {
        UUID actorId = createUser(
                true, true, "Actor", "count_actor"
        );
        for (int index = 0; index < 6; index++) {
            UUID friendId = createUser(
                    true,
                    true,
                    "Friend " + index,
                    "count_friend_" + index
            );
            insertFriendship(
                    uuid(110 + index),
                    actorId,
                    friendId,
                    BASE_TIME.plusSeconds(index)
            );
        }
        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();

        statistics.clear();
        queryService.getOwnFriends(actorId, PageRequest.of(0, 1));
        long smallPageStatements = statistics.getPrepareStatementCount();
        statistics.clear();
        queryService.getOwnFriends(actorId, PageRequest.of(0, 6));
        long largePageStatements = statistics.getPrepareStatementCount();

        assertThat(smallPageStatements).isEqualTo(5L);
        assertThat(largePageStatements).isEqualTo(smallPageStatements);
    }

    @Test
    void blockedListStatementCountsRemainBoundedAsPageSizeGrows() {
        UUID actorId = createUser(
                false, false, "Actor", null
        );
        for (int index = 0; index < 6; index++) {
            UUID blockedId = createUser(
                    false,
                    index % 2 == 0,
                    "Blocked " + index,
                    index % 2 == 0 ? "blocked_count_" + index : null
            );
            insertBlock(
                    actorId,
                    blockedId,
                    BASE_TIME.plusSeconds(index)
            );
        }
        Statistics statistics = entityManagerFactory
                .unwrap(SessionFactory.class)
                .getStatistics();

        statistics.clear();
        queryService.getOwnBlockedUsers(actorId, PageRequest.of(0, 1));
        long smallPageStatements = statistics.getPrepareStatementCount();
        statistics.clear();
        queryService.getOwnBlockedUsers(actorId, PageRequest.of(0, 6));
        long largePageStatements = statistics.getPrepareStatementCount();

        assertThat(smallPageStatements).isEqualTo(4L);
        assertThat(largePageStatements).isEqualTo(smallPageStatements);
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username
    ) {
        return createUser(
                verified,
                onboarded,
                displayName,
                username,
                UUID.randomUUID()
        );
    }

    private UUID createUser(
            boolean verified,
            boolean onboarded,
            String displayName,
            String username,
            UUID userId
    ) {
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
                .param("createdAt", OffsetDateTime.parse(
                        "2026-01-01T00:00:00Z"
                ))
                .param(
                        "verifiedAt",
                        verified ? OffsetDateTime.parse(
                                "2026-01-01T00:00:00Z"
                        ) : null,
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .update();
        if (onboarded) {
            jdbcClient.sql("""
                    INSERT INTO user_profiles (user_id, username)
                    VALUES (:userId, :username)
                    """)
                    .param("userId", userId)
                    .param("username", username)
                    .update();
        }
        createdUserIds.add(userId);
        return userId;
    }

    private void setAvatar(UUID userId, String avatarObjectKey) {
        jdbcClient.sql("""
                UPDATE user_profiles
                SET avatar_object_key = :avatarObjectKey
                WHERE user_id = :userId
                """)
                .param("avatarObjectKey", avatarObjectKey)
                .param("userId", userId)
                .update();
    }

    private void insertFriendship(
            UUID friendshipId,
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
                .param("id", friendshipId)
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

    private long activeFriendshipCount(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);
        return jdbcClient.sql("""
                SELECT count(*) FROM friendships
                WHERE user_low_id = :lowId
                  AND user_high_id = :highId
                  AND ended_at IS NULL
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private String currentIsolation() {
        return jdbcClient.sql("SHOW transaction_isolation")
                .query(String.class)
                .single();
    }

    private String currentDatabaseReadOnly() {
        return jdbcClient.sql("SHOW transaction_read_only")
                .query(String.class)
                .single();
    }

    private void assertIneligible(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendManagementException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        FriendManagementFailureReason
                                                .ACTOR_NOT_ELIGIBLE
                                )
                );
    }

    private static UUID uuid(long value) {
        return new UUID(0L, value);
    }
}
