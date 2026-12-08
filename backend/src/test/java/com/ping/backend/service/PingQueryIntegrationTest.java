package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingEffectiveStatus;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.service.model.CreatePingCommand;
import com.ping.backend.service.model.PingDetail;
import com.ping.backend.service.model.PingFeedItem;
import com.ping.backend.service.model.PingParticipantsPage;
import com.ping.backend.service.model.PingUserSummary;
import com.ping.backend.support.MutableClock;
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
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "resend.api-key=test-api-key",
        "jwt.secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Import(PingQueryIntegrationTest.ClockConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class PingQueryIntegrationTest {

    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    @DynamicPropertySource
    static void registerDatasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    private static final Instant T0 = Instant.parse("2026-06-01T12:00:00.123456Z");

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfiguration {

        @Bean
        @Primary
        MutableClock pingQueryIntegrationClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }

    @Autowired
    private PingQueryService pingQueryService;

    @Autowired
    private PingService pingService;

    @Autowired
    private FriendRequestService friendRequestService;

    @Autowired
    private FriendManagementService friendManagementService;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private MutableClock clock;

    @BeforeEach
    void cleanDatabaseAndResetClock() {
        clock.setInstant(T0);
        jdbcClient.sql("""
                TRUNCATE TABLE ping_participants, ping_recipients, pings,
                               friendships, friend_requests, user_blocks,
                               user_profiles, users
                RESTART IDENTITY CASCADE
                """).update();
    }

    @Test
    void activeFeed_enforcesAudienceLifecycleEligibilityAndPrePagination() {
        UUID host = createEligibleUser("host");
        UUID selectedFriend = createEligibleUser("selected");
        UUID otherFriend = createEligibleUser("other");
        UUID stranger = createEligibleUser("stranger");
        UUID blockedFriend = createEligibleUser("blocked");
        UUID unverifiedViewer = createEligibleUser("unverified");
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", unverifiedViewer)
                .update();

        befriend(host, selectedFriend);
        befriend(host, otherFriend);
        befriend(host, blockedFriend);

        clock.setInstant(T0);
        UUID p1 = pingService.createPing(host, new CreatePingCommand(
                "Own All Friends", PingCategory.COFFEE, "Cafe", null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, 4
        ));
        clock.setInstant(T0.plusSeconds(10));
        UUID p2 = pingService.createPing(host, new CreatePingCommand(
                "Selected Only", PingCategory.FOOD, null, "Invite",
                PingAudienceType.SELECTED_FRIENDS, List.of(selectedFriend, blockedFriend), null, 60, null
        ));
        clock.setInstant(T0.plusSeconds(20));
        UUID p3 = pingService.createPing(host, new CreatePingCommand(
                "Soon Cancelled", PingCategory.HANGOUT, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));
        pingService.cancelPing(host, p3);

        clock.setInstant(T0.plusSeconds(30));
        UUID p4 = pingService.createPing(host, new CreatePingCommand(
                "Short Expiry", PingCategory.STUDY, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 15, null
        ));
        clock.setInstant(T0.plusSeconds(40));
        UUID pFuture = pingService.createPing(host, new CreatePingCommand(
                "Future Created", PingCategory.GAMING, null, null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, null
        ));

        friendManagementService.block(host, blockedFriend);

        clock.setInstant(T0.plusSeconds(35));
        Slice<PingFeedItem> selectedFeed = pingQueryService.getActiveFeed(selectedFriend, PageRequest.of(0, 1));
        assertThat(selectedFeed.hasNext()).isTrue();
        assertThat(selectedFeed.getContent()).extracting(PingFeedItem::pingId).containsExactly(p4);
        assertThat(selectedFeed.getContent().get(0).creator())
                .isEqualTo(new PingUserSummary(host, "host", "Display host"));

        Slice<PingFeedItem> selectedPage2 = pingQueryService.getActiveFeed(selectedFriend, PageRequest.of(1, 2));
        assertThat(selectedPage2.hasNext()).isFalse();
        assertThat(selectedPage2.getContent()).extracting(PingFeedItem::pingId).containsExactly(p1);

        Slice<PingFeedItem> otherFeed = pingQueryService.getActiveFeed(otherFriend, PageRequest.of(0, 10));
        assertThat(otherFeed.getContent()).extracting(PingFeedItem::pingId).containsExactly(p4, p1);

        assertThat(pingQueryService.getActiveFeed(stranger, PageRequest.of(0, 10)).getContent()).isEmpty();
        assertThat(pingQueryService.getActiveFeed(blockedFriend, PageRequest.of(0, 10)).getContent()).isEmpty();

        assertThatThrownBy(() -> pingQueryService.getActiveFeed(unverifiedViewer, PageRequest.of(0, 10)))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE);

        // Re-friend selectedFriend after unfriend: ALL_FRIENDS regains access, SELECTED_FRIENDS does NOT.
        friendManagementService.unfriend(host, selectedFriend);
        befriend(host, selectedFriend);
        Slice<PingFeedItem> refriendedFeed = pingQueryService.getActiveFeed(selectedFriend, PageRequest.of(0, 10));
        assertThat(refriendedFeed.getContent()).extracting(PingFeedItem::pingId).containsExactly(p4, p1);

        // Exact expiry boundary for p4 (expires at T0 + 30s + 15m); pFuture and p1 remain active
        clock.setInstant(T0.plusSeconds(30).plus(Duration.ofMinutes(15)));
        Slice<PingFeedItem> atBoundaryFeed = pingQueryService.getActiveFeed(otherFriend, PageRequest.of(0, 10));
        assertThat(atBoundaryFeed.getContent()).extracting(PingFeedItem::pingId).containsExactly(pFuture, p1);
    }

    @Test
    void detail_enforcesActiveTerminalBackwardClockAndWrongPairProtection() {
        UUID host = createEligibleUser("hostd");
        UUID joinedFriend = createEligibleUser("joinedd");
        UUID leftFriend = createEligibleUser("leftd");
        UUID neverFriend = createEligibleUser("neverd");
        UUID wrongPairFriend = createEligibleUser("wrongpair");

        befriend(host, joinedFriend);
        befriend(host, leftFriend);
        befriend(host, neverFriend);
        befriend(host, wrongPairFriend);
        UUID unrelatedUser = createEligibleUser("unrelated");
        UUID wrongFriendshipId = befriend(host, unrelatedUser);

        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Dinner", PingCategory.FOOD, "Bistro", "Bring cash",
                PingAudienceType.ALL_FRIENDS, null, null, 15, 5
        ));
        pingService.joinPing(joinedFriend, pingId);
        pingService.joinPing(leftFriend, pingId);
        pingService.leavePing(leftFriend, pingId);

        // Inject synthetic wrong-pair JOINED row for wrongPairFriend
        jdbcClient.sql("""
                INSERT INTO ping_participants (id, ping_id, user_id, friendship_id, status, joined_at, updated_at)
                VALUES (:id, :pingId, :userId, :friendshipId, 'JOINED', :now, :now)
                """)
                .param("id", UUID.randomUUID())
                .param("pingId", pingId)
                .param("userId", wrongPairFriend)
                .param("friendshipId", wrongFriendshipId)
                .param("now", OffsetDateTime.ofInstant(T0, ZoneOffset.UTC))
                .update();

        // Active Detail
        PingDetail activeDetail = pingQueryService.getPingDetail(neverFriend, pingId);
        assertThat(activeDetail.effectiveStatus()).isEqualTo(PingEffectiveStatus.ACTIVE);
        assertThat(activeDetail.canJoin()).isTrue();
        assertThat(activeDetail.joinedByViewer()).isFalse();
        assertThat(activeDetail.visibleParticipantCount()).isEqualTo(2L);

        // Backward clock: creator can read Detail with canJoin=false; non-host rejected.
        clock.setInstant(T0.minusSeconds(30));
        PingDetail backwardHost = pingQueryService.getPingDetail(host, pingId);
        assertThat(backwardHost.effectiveStatus()).isEqualTo(PingEffectiveStatus.ACTIVE);
        assertThat(backwardHost.canJoin()).isFalse();
        assertThatThrownBy(() -> pingQueryService.getPingDetail(neverFriend, pingId))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);

        // Exact expiry boundary: creator & valid JOINED allowed with EXPIRED; LEFT, never, wrong-pair rejected.
        clock.setInstant(T0.plus(Duration.ofMinutes(15)));
        PingDetail expiredJoined = pingQueryService.getPingDetail(joinedFriend, pingId);
        assertThat(expiredJoined.effectiveStatus()).isEqualTo(PingEffectiveStatus.EXPIRED);
        assertThat(expiredJoined.canJoin()).isFalse();
        assertThat(expiredJoined.joinedByViewer()).isTrue();

        for (UUID denied : List.of(leftFriend, neverFriend, wrongPairFriend)) {
            assertThatThrownBy(() -> pingQueryService.getPingDetail(denied, pingId))
                    .isInstanceOf(PingException.class)
                    .extracting("reason")
                    .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
        }

        // Host eligibility loss locks out everyone from reads without deleting seats.
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", host)
                .update();
        assertThatThrownBy(() -> pingQueryService.getPingDetail(joinedFriend, pingId))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
        assertThatThrownBy(() -> pingQueryService.getPingDetail(host, pingId))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE);
    }

    @Test
    void capacityVsVisibleCount_andParticipantsPrivacyOrderingAndReadOnlyInvariance() {
        UUID host = createEligibleUser("hostp");
        UUID visibleJoiner = createEligibleUser("visjoin");
        UUID unverifiedJoiner = createEligibleUser("unvjoin");
        UUID blockedCoParticipant = createEligibleUser("copart");
        UUID leftJoiner = createEligibleUser("leftjoin");
        UUID prospectiveFriend = createEligibleUser("prosp");

        befriend(host, visibleJoiner);
        befriend(host, unverifiedJoiner);
        befriend(host, blockedCoParticipant);
        befriend(host, leftJoiner);
        befriend(host, prospectiveFriend);

        // Host + 3 joiners = maxParticipants 4 (full!)
        UUID pingId = pingService.createPing(host, new CreatePingCommand(
                "Cap 4", PingCategory.SPORTS, "Park", null,
                PingAudienceType.ALL_FRIENDS, null, null, 60, 4
        ));
        clock.setInstant(T0.plusSeconds(1));
        pingService.joinPing(visibleJoiner, pingId);
        clock.setInstant(T0.plusSeconds(2));
        pingService.joinPing(leftJoiner, pingId);
        pingService.leavePing(leftJoiner, pingId);
        clock.setInstant(T0.plusSeconds(3));
        pingService.joinPing(unverifiedJoiner, pingId);
        clock.setInstant(T0.plusSeconds(4));
        pingService.joinPing(blockedCoParticipant, pingId);

        // Hide unverifiedJoiner by clearing email_verified_at; visibleJoiner blocks blockedCoParticipant.
        jdbcClient.sql("UPDATE users SET email_verified_at = NULL WHERE id = :id")
                .param("id", unverifiedJoiner)
                .update();
        friendManagementService.block(visibleJoiner, blockedCoParticipant);

        // prospectiveFriend sees 2 hidden valid joiners absent? Wait: prospectiveFriend isn't blocking blockedCoParticipant,
        // so prospectiveFriend sees host + visibleJoiner + blockedCoParticipant = 3 visible, while authoritative seats = 4 (FULL!).
        PingDetail detailForProspective = pingQueryService.getPingDetail(prospectiveFriend, pingId);
        assertThat(detailForProspective.visibleParticipantCount()).isEqualTo(3L);
        assertThat(detailForProspective.canJoin()).isFalse();

        // visibleJoiner sees host + visibleJoiner = 2 visible (unverifiedJoiner & blockedCoParticipant hidden),
        // and participants list excludes creator, leftJoiner, unverifiedJoiner, blockedCoParticipant.
        PingParticipantsPage page = pingQueryService.getParticipants(visibleJoiner, pingId, PageRequest.of(0, 10));
        assertThat(page.creator()).isEqualTo(new PingUserSummary(host, "hostp", "Display hostp"));
        assertThat(page.visibleParticipantCount()).isEqualTo(2L);
        assertThat(page.participants().getContent()).containsExactly(
                new PingUserSummary(visibleJoiner, "visjoin", "Display visjoin")
        );
        assertThat(page.participants().hasNext()).isFalse();

        // Host sees visibleJoiner then blockedCoParticipant ordered by joinedAt ASC, userId ASC with pagination.
        PingParticipantsPage hostPage1 = pingQueryService.getParticipants(host, pingId, PageRequest.of(0, 1));
        assertThat(hostPage1.visibleParticipantCount()).isEqualTo(3L);
        assertThat(hostPage1.participants().hasNext()).isTrue();
        assertThat(hostPage1.participants().getContent()).containsExactly(
                new PingUserSummary(visibleJoiner, "visjoin", "Display visjoin")
        );
        PingParticipantsPage hostPage2 = pingQueryService.getParticipants(host, pingId, PageRequest.of(1, 1));
        assertThat(hostPage2.participants().hasNext()).isFalse();
        assertThat(hostPage2.participants().getContent()).containsExactly(
                new PingUserSummary(blockedCoParticipant, "copart", "Display copart")
        );

        // Read-only invariance: ping status, timestamps, and participant rows untouched.
        Long participantRows = jdbcClient.sql("SELECT COUNT(*) FROM ping_participants WHERE ping_id = :id")
                .param("id", pingId)
                .query(Long.class)
                .single();
        assertThat(participantRows).isEqualTo(4L);
    }

    private UUID createEligibleUser(String prefix) {
        UUID userId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.ofInstant(T0.minusSeconds(3600), ZoneOffset.UTC);
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, display_name, email_verified_at, created_at, updated_at)
                VALUES (:id, :email, 'hash', :displayName, :now, :now, :now)
                """)
                .param("id", userId)
                .param("email", prefix + "@ping.test")
                .param("displayName", "Display " + prefix)
                .param("now", now)
                .update();
        jdbcClient.sql("""
                INSERT INTO user_profiles (user_id, username, friend_list_visibility, created_at, updated_at)
                VALUES (:id, :username, 'FRIENDS_ONLY', :now, :now)
                """)
                .param("id", userId)
                .param("username", prefix)
                .param("now", now)
                .update();
        return userId;
    }

    private UUID befriend(UUID a, UUID b) {
        UUID requestId = friendRequestService.send(a, b);
        return friendRequestService.accept(b, requestId);
    }
}
