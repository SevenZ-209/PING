package com.ping.backend.repository;

import com.ping.backend.entity.Ping;
import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingRecipient;
import com.ping.backend.entity.PingRecipientId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class PingRecipientRepositoryIntegrationTest {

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
    private PingRecipientRepository recipientRepository;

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
            jdbcClient.sql("DELETE FROM users WHERE id = :userId")
                    .param("userId", userId)
                    .update();
        }
        createdUserIds.clear();
    }

    @Test
    void persistAllRawAndValidInvitationQueries_enforceGenerationPairAndBlockBoundaries() {
        UUID creator = createUser();
        UUID validFriend = createUser();
        UUID reFriendedFriend = createUser();
        UUID blockedFriend = createUser();
        UUID wrongPairFriend = createUser();

        UUID fValid = insertFriendship(creator, validFriend, BASE_TIME.minusSeconds(60), null);
        UUID fOld = insertFriendship(creator, reFriendedFriend, BASE_TIME.minusSeconds(60), BASE_TIME.minusSeconds(10));
        insertFriendship(creator, reFriendedFriend, BASE_TIME.minusSeconds(5), null);
        UUID fBlocked = insertFriendship(creator, blockedFriend, BASE_TIME.minusSeconds(60), null);
        UUID fUnrelated = insertFriendship(validFriend, wrongPairFriend, BASE_TIME.minusSeconds(60), null);

        UUID selectedPingId = UUID.randomUUID();
        UUID allFriendsPingId = UUID.randomUUID();

        transactionTemplate.executeWithoutResult(status -> {
            pingRepository.persist(Ping.create(
                    selectedPingId,
                    creator,
                    "Selected Dinner",
                    PingCategory.FOOD,
                    null,
                    null,
                    PingAudienceType.SELECTED_FRIENDS,
                    null,
                    EXPIRES_AT,
                    null,
                    BASE_TIME
            ));
            pingRepository.persist(Ping.create(
                    allFriendsPingId,
                    creator,
                    "All Friends Ping",
                    PingCategory.COFFEE,
                    null,
                    null,
                    PingAudienceType.ALL_FRIENDS,
                    null,
                    EXPIRES_AT,
                    null,
                    BASE_TIME
            ));
            recipientRepository.persistAll(List.of(
                    PingRecipient.create(selectedPingId, validFriend, fValid, BASE_TIME),
                    PingRecipient.create(selectedPingId, reFriendedFriend, fOld, BASE_TIME),
                    PingRecipient.create(selectedPingId, blockedFriend, fBlocked, BASE_TIME),
                    PingRecipient.create(selectedPingId, wrongPairFriend, fUnrelated, BASE_TIME),
                    PingRecipient.create(allFriendsPingId, validFriend, fValid, BASE_TIME)
            ));
            recipientRepository.flush();
        });

        insertBlock(blockedFriend, creator);

        assertThat(recipientRepository.findRawByPingIdAndRecipientId(selectedPingId, validFriend))
                .get()
                .extracting(PingRecipient::getId)
                .isEqualTo(new PingRecipientId(selectedPingId, validFriend));
        assertThat(recipientRepository.findRawFriendshipIdByPingIdAndRecipientId(selectedPingId, reFriendedFriend))
                .contains(fOld);
        assertThat(recipientRepository.findRawFriendshipIdByPingIdAndRecipientId(selectedPingId, wrongPairFriend))
                .contains(fUnrelated);
        assertThat(recipientRepository.findRawFriendshipIdByPingIdAndRecipientId(selectedPingId, UUID.randomUUID()))
                .isEmpty();

        assertThat(recipientRepository.existsValidInvitation(selectedPingId, creator, validFriend)).isTrue();
        assertThat(recipientRepository.existsValidInvitation(selectedPingId, creator, reFriendedFriend)).isFalse();
        assertThat(recipientRepository.existsValidInvitation(selectedPingId, creator, blockedFriend)).isFalse();
        assertThat(recipientRepository.existsValidInvitation(selectedPingId, creator, wrongPairFriend)).isFalse();
        assertThat(recipientRepository.existsValidInvitation(allFriendsPingId, creator, validFriend)).isFalse();
        assertThat(recipientRepository.existsValidInvitation(selectedPingId, UUID.randomUUID(), validFriend)).isFalse();
    }

    private UUID createUser() {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users
                    (id, email, password_hash, display_name,
                     created_at, updated_at, email_verified_at)
                VALUES
                    (:id, :email, 'hash', 'Recipient User', :ts, :ts, :ts)
                """)
                .param("id", id)
                .param("email", id + "@example.com")
                .param("ts", ts)
                .update();
        createdUserIds.add(id);
        return id;
    }

    private UUID insertFriendship(UUID first, UUID second, Instant createdAt, Instant endedAt) {
        UUID id = UUID.randomUUID();
        UUID low = Long.compareUnsigned(first.getMostSignificantBits(), second.getMostSignificantBits()) < 0
                ? first
                : Long.compareUnsigned(first.getMostSignificantBits(), second.getMostSignificantBits()) > 0
                ? second
                : Long.compareUnsigned(first.getLeastSignificantBits(), second.getLeastSignificantBits()) < 0 ? first : second;
        UUID high = low.equals(first) ? second : first;
        jdbcClient.sql("""
                INSERT INTO friendships
                    (id, user_low_id, user_high_id, created_at, ended_at, ended_by, end_reason)
                VALUES
                    (:id, :low, :high, :createdAt, :endedAt, :endedBy, :reason)
                """)
                .param("id", id)
                .param("low", low)
                .param("high", high)
                .param("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC))
                .param("endedAt", endedAt == null ? null : OffsetDateTime.ofInstant(endedAt, ZoneOffset.UTC))
                .param("endedBy", endedAt == null ? null : first)
                .param("reason", endedAt == null ? null : "UNFRIENDED")
                .update();
        return id;
    }

    private void insertBlock(UUID blocker, UUID blocked) {
        jdbcClient.sql("""
                INSERT INTO user_blocks (blocker_id, blocked_id, created_at)
                VALUES (:blocker, :blocked, :ts)
                """)
                .param("blocker", blocker)
                .param("blocked", blocked)
                .param("ts", OffsetDateTime.ofInstant(BASE_TIME, ZoneOffset.UTC))
                .update();
    }
}
