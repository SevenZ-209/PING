package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.support.MutableClock;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-timeout=10000",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(FriendRequestResolutionIntegrationTest.ClockConfiguration.class)
class FriendRequestResolutionIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    private static final Instant NOW = Instant.parse(
            "2026-01-12T00:00:00.123456789Z"
    );

    private static final Instant DB_NOW = NOW.truncatedTo(
            java.time.temporal.ChronoUnit.MICROS
    );

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock friendRequestResolutionTestClock() {
            return new MutableClock(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private FriendRequestService friendRequestService;

    @MockitoSpyBean
    private FriendRequestRepository friendRequestRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock clock;

    private final List<UUID> createdUserIds = new ArrayList<>();

    @BeforeEach
    void resetClock() {
        clock.setInstant(NOW);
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
    void decline_preservesImmutableFieldsAndCreatesNoFriendship() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        RequestRow before = requestRow(requestId);

        friendRequestService.decline(recipientId, requestId);

        RequestRow after = requestRow(requestId);
        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.requesterId()).isEqualTo(before.requesterId());
        assertThat(after.recipientId()).isEqualTo(before.recipientId());
        assertThat(after.createdAt()).isEqualTo(before.createdAt());
        assertThat(after.status()).isEqualTo("DECLINED");
        assertThat(after.resolvedAt()).isEqualTo(DB_NOW);
        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void cancel_preservesImmutableFieldsAndCreatesNoFriendship() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        RequestRow before = requestRow(requestId);

        friendRequestService.cancel(requesterId, requestId);

        RequestRow after = requestRow(requestId);
        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.requesterId()).isEqualTo(before.requesterId());
        assertThat(after.recipientId()).isEqualTo(before.recipientId());
        assertThat(after.createdAt()).isEqualTo(before.createdAt());
        assertThat(after.status()).isEqualTo("CANCELLED");
        assertThat(after.resolvedAt()).isEqualTo(DB_NOW);
        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void resolution_wrongActorDirectionAndMissingRequestAreNotAccessible() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID unrelatedId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );

        assertReason(
                () -> friendRequestService.decline(requesterId, requestId),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> friendRequestService.cancel(recipientId, requestId),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> friendRequestService.decline(unrelatedId, requestId),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );
        assertReason(
                () -> friendRequestService.cancel(
                        requesterId,
                        UUID.randomUUID()
                ),
                FriendRequestFailureReason.REQUEST_NOT_ACCESSIBLE
        );

        assertThat(requestRow(requestId).status()).isEqualTo("PENDING");
    }

    @Test
    void resolution_repeatedAndCrossTerminalOperationsPreserveTimestamps() {
        UUID firstRequester = createEligibleUser();
        UUID firstRecipient = createEligibleUser();
        UUID declinedId = friendRequestService.send(
                firstRequester,
                firstRecipient
        );
        friendRequestService.decline(firstRecipient, declinedId);
        RequestRow declined = requestRow(declinedId);

        clock.setInstant(NOW.plusSeconds(10));
        assertReason(
                () -> friendRequestService.decline(
                        firstRecipient,
                        declinedId
                ),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );
        assertReason(
                () -> friendRequestService.cancel(
                        firstRequester,
                        declinedId
                ),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );
        assertThat(requestRow(declinedId)).isEqualTo(declined);

        UUID secondRequester = createEligibleUser();
        UUID secondRecipient = createEligibleUser();
        UUID cancelledId = friendRequestService.send(
                secondRequester,
                secondRecipient
        );
        friendRequestService.cancel(secondRequester, cancelledId);
        RequestRow cancelled = requestRow(cancelledId);

        clock.setInstant(NOW.plusSeconds(20));
        assertReason(
                () -> friendRequestService.cancel(
                        secondRequester,
                        cancelledId
                ),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );
        assertReason(
                () -> friendRequestService.decline(
                        secondRecipient,
                        cancelledId
                ),
                FriendRequestFailureReason.REQUEST_NOT_PENDING
        );
        assertThat(requestRow(cancelledId)).isEqualTo(cancelled);
    }

    @Test
    void resolution_requiresOnlyExistingAuthorizedActor() {
        UUID firstRequester = createEligibleUser();
        UUID firstRecipient = createEligibleUser();
        UUID declineId = friendRequestService.send(
                firstRequester,
                firstRecipient
        );
        removeEligibility(firstRequester);
        removeEligibility(firstRecipient);

        friendRequestService.decline(firstRecipient, declineId);

        UUID secondRequester = createEligibleUser();
        UUID secondRecipient = createEligibleUser();
        UUID cancelId = friendRequestService.send(
                secondRequester,
                secondRecipient
        );
        removeEligibility(secondRequester);
        removeEligibility(secondRecipient);

        friendRequestService.cancel(secondRequester, cancelId);

        assertThat(requestRow(declineId).status()).isEqualTo("DECLINED");
        assertThat(requestRow(cancelId).status()).isEqualTo("CANCELLED");
    }

    @Test
    void decline_enforcesDirectionalCooldownAndExactBoundary() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID declinedId = friendRequestService.send(
                requesterId,
                recipientId
        );
        friendRequestService.decline(recipientId, declinedId);

        clock.setInstant(DB_NOW.plus(Duration.ofHours(24)).minusNanos(1_000));
        assertReason(
                () -> friendRequestService.send(requesterId, recipientId),
                FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE
        );

        UUID reverseId = friendRequestService.send(
                recipientId,
                requesterId
        );
        friendRequestService.cancel(recipientId, reverseId);

        clock.setInstant(DB_NOW.plus(Duration.ofHours(24)));
        UUID boundaryId = friendRequestService.send(
                requesterId,
                recipientId
        );

        assertThat(boundaryId).isNotEqualTo(declinedId);
        assertThat(requestRow(declinedId).status()).isEqualTo("DECLINED");
        assertThat(requestRow(boundaryId).status()).isEqualTo("PENDING");
        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void cancel_allowsImmediateResendWithNewIdentityAndPreservesHistory() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID cancelledId = friendRequestService.send(
                requesterId,
                recipientId
        );
        friendRequestService.cancel(requesterId, cancelledId);
        RequestRow cancelled = requestRow(cancelledId);

        UUID resendId = friendRequestService.send(
                requesterId,
                recipientId
        );

        assertThat(resendId).isNotEqualTo(cancelledId);
        assertThat(requestRow(cancelledId)).isEqualTo(cancelled);
        assertThat(requestRow(resendId).status()).isEqualTo("PENDING");
        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    @Test
    void cancellation_doesNotResetEarlierDeclineCooldown() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        Instant declinedAt = DB_NOW.minus(Duration.ofHours(1));
        insertRequest(
                requesterId,
                recipientId,
                "DECLINED",
                declinedAt.minusSeconds(1),
                declinedAt
        );
        insertRequest(
                requesterId,
                recipientId,
                "CANCELLED",
                DB_NOW.minusSeconds(30),
                DB_NOW.minusSeconds(20)
        );

        assertReason(
                () -> friendRequestService.send(requesterId, recipientId),
                FriendRequestFailureReason.DECLINE_COOLDOWN_ACTIVE
        );
    }

    @Test
    void resolution_failureAfterFlushedUpdateRollsBackDatabaseState() {
        UUID requesterId = createEligibleUser();
        UUID recipientId = createEligibleUser();
        UUID requestId = friendRequestService.send(
                requesterId,
                recipientId
        );
        AtomicBoolean terminalUpdateReachedDatabase = new AtomicBoolean();
        DataIntegrityViolationException failure =
                new DataIntegrityViolationException("controlled failure");

        doAnswer(invocation -> {
            entityManager.flush();
            terminalUpdateReachedDatabase.set(
                    "DECLINED".equals(requestRow(requestId).status())
            );
            throw failure;
        }).when(friendRequestRepository).flush();

        assertThatThrownBy(() ->
                friendRequestService.decline(recipientId, requestId)
        ).isSameAs(failure);

        assertThat(terminalUpdateReachedDatabase).isTrue();
        assertThat(requestRow(requestId)).satisfies(row -> {
            assertThat(row.status()).isEqualTo("PENDING");
            assertThat(row.resolvedAt()).isNull();
        });
        assertThat(friendshipCount(requesterId, recipientId)).isZero();
    }

    private UUID createEligibleUser() {
        UUID userId = UUID.randomUUID();
        Instant createdAt = NOW.minus(Duration.ofDays(10));

        jdbcClient.sql("""
                INSERT INTO users (
                    id, email, password_hash, display_name,
                    created_at, updated_at, email_verified_at
                ) VALUES (
                    :id, :email, :passwordHash, :displayName,
                    :createdAt, :createdAt, :createdAt
                )
                """)
                .param("id", userId)
                .param("email", userId + "@example.com")
                .param("passwordHash", "test-hash")
                .param("displayName", "Test User")
                .param("createdAt", dbTime(createdAt))
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username)
                VALUES (:userId, :username)
                """)
                .param("userId", userId)
                .param("username", "u" + userId.toString()
                        .replace("-", "").substring(0, 20))
                .update();

        createdUserIds.add(userId);
        return userId;
    }

    private void removeEligibility(UUID userId) {
        jdbcClient.sql("DELETE FROM user_profiles WHERE user_id = :userId")
                .param("userId", userId)
                .update();
        jdbcClient.sql("""
                UPDATE users SET email_verified_at = NULL WHERE id = :userId
                """)
                .param("userId", userId)
                .update();
    }

    private UUID insertRequest(
            UUID requesterId,
            UUID recipientId,
            String status,
            Instant createdAt,
            Instant resolvedAt
    ) {
        UUID requestId = UUID.randomUUID();

        jdbcClient.sql("""
                INSERT INTO friend_requests (
                    id, requester_id, recipient_id,
                    status, created_at, resolved_at
                ) VALUES (
                    :id, :requesterId, :recipientId,
                    :status, :createdAt, :resolvedAt
                )
                """)
                .param("id", requestId)
                .param("requesterId", requesterId)
                .param("recipientId", recipientId)
                .param("status", status)
                .param("createdAt", dbTime(createdAt))
                .param(
                        "resolvedAt",
                        dbTime(resolvedAt),
                        Types.TIMESTAMP_WITH_TIMEZONE
                )
                .update();

        return requestId;
    }

    private RequestRow requestRow(UUID requestId) {
        return jdbcClient.sql("""
                SELECT id, requester_id, recipient_id,
                       status, created_at, resolved_at
                FROM friend_requests
                WHERE id = :requestId
                """)
                .param("requestId", requestId)
                .query((row, rowNumber) -> new RequestRow(
                        row.getObject("id", UUID.class),
                        row.getObject("requester_id", UUID.class),
                        row.getObject("recipient_id", UUID.class),
                        row.getString("status"),
                        row.getObject("created_at", OffsetDateTime.class)
                                .toInstant(),
                        nullableInstant(row.getObject(
                                "resolved_at",
                                OffsetDateTime.class
                        ))
                ))
                .single();
    }

    private long friendshipCount(UUID firstId, UUID secondId) {
        UserPair pair = UserPair.of(firstId, secondId);

        return jdbcClient.sql("""
                SELECT COUNT(*) FROM friendships
                WHERE user_low_id = :lowId AND user_high_id = :highId
                """)
                .param("lowId", pair.lowId())
                .param("highId", pair.highId())
                .query(Long.class)
                .single();
    }

    private void assertReason(
            Runnable operation,
            FriendRequestFailureReason expectedReason
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(expectedReason)
                );
    }

    private static Instant nullableInstant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime dbTime(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private record RequestRow(
            UUID id,
            UUID requesterId,
            UUID recipientId,
            String status,
            Instant createdAt,
            Instant resolvedAt
    ) {
    }
}
