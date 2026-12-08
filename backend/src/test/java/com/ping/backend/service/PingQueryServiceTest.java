package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingCategory;
import com.ping.backend.entity.PingEffectiveStatus;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.exception.PingException;
import com.ping.backend.exception.PingFailureReason;
import com.ping.backend.repository.PingDetailCandidate;
import com.ping.backend.repository.PingFeedCandidate;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingParticipationSummary;
import com.ping.backend.repository.PingRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.PingDetail;
import com.ping.backend.service.model.PingFeedItem;
import com.ping.backend.service.model.PingParticipantsPage;
import com.ping.backend.service.model.PingUserSummary;
import com.ping.backend.support.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PingQueryServiceTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00.123456Z");
    private static final UUID VIEWER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID CREATOR_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID OTHER_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID PING_1 = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID PING_2 = UUID.fromString("00000000-0000-0000-0000-000000000102");
    private static final UUID PING_3 = UUID.fromString("00000000-0000-0000-0000-000000000103");
    private static final Pageable PAGEABLE = PageRequest.of(0, 20);

    @Mock
    private PingActorAuthorizationService actorAuthorizationService;

    @Mock
    private PingRepository pingRepository;

    @Mock
    private PingParticipantRepository pingParticipantRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    private MutableClock clock;
    private PingQueryService queryService;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(NOW, ZoneOffset.UTC);
        queryService = new PingQueryService(
                actorAuthorizationService,
                new PingOperationTime(clock),
                pingRepository,
                pingParticipantRepository,
                userRepository,
                userProfileRepository
        );
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
    }

    @AfterEach
    void clearTransactionSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(null);
    }

    @Test
    void actorEligibilityFailure_preventsProtectedQueriesAcrossAllReadOperations() {
        doThrow(new CurrentUserNotFoundException())
                .when(actorAuthorizationService)
                .requireSociallyEligibleActor(VIEWER_ID);

        assertThatThrownBy(() -> queryService.getActiveFeed(VIEWER_ID, PAGEABLE))
                .isInstanceOf(CurrentUserNotFoundException.class);
        verifyNoInteractions(pingRepository, pingParticipantRepository, userRepository, userProfileRepository);

        doThrow(new PingException(PingFailureReason.ACTOR_NOT_ELIGIBLE))
                .when(actorAuthorizationService)
                .requireSociallyEligibleActor(VIEWER_ID);

        assertThatThrownBy(() -> queryService.getPingDetail(VIEWER_ID, PING_1))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE);
        assertThatThrownBy(() -> queryService.getParticipants(VIEWER_ID, PING_1, PAGEABLE))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.ACTOR_NOT_ELIGIBLE);
        verifyNoInteractions(pingRepository, pingParticipantRepository, userRepository, userProfileRepository);
    }

    @Test
    void getActiveFeed_emptySliceSkipsBatchEnrichment() {
        when(pingRepository.findAuthorizedActiveFeed(VIEWER_ID, NOW, PAGEABLE))
                .thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));

        Slice<PingFeedItem> result = queryService.getActiveFeed(VIEWER_ID, PAGEABLE);

        assertThat(result.getContent()).isEmpty();
        assertThat(result.hasNext()).isFalse();
        verifyNoInteractions(pingParticipantRepository, userRepository, userProfileRepository);
    }

    @Test
    void getActiveFeed_batchesParticipationAndDistinctCreatorEnrichmentWithAccurateFlags() {
        PingFeedCandidate ownZeroJoiners = feedCandidate(PING_1, VIEWER_ID, 4);
        PingFeedCandidate friendFullWithHidden = feedCandidate(PING_2, CREATOR_ID, 3);
        PingFeedCandidate friendAlreadyJoinedUnlimited = feedCandidate(PING_3, CREATOR_ID, null);

        when(pingRepository.findAuthorizedActiveFeed(VIEWER_ID, NOW, PAGEABLE))
                .thenReturn(new SliceImpl<>(
                        List.of(ownZeroJoiners, friendFullWithHidden, friendAlreadyJoinedUnlimited),
                        PAGEABLE,
                        true
                ));
        when(pingParticipantRepository.findParticipationSummaries(
                List.of(PING_1, PING_2, PING_3),
                VIEWER_ID
        )).thenReturn(List.of(
                new PingParticipationSummary(PING_1, 0, 0, false),
                new PingParticipationSummary(PING_2, 2, 1, false),
                new PingParticipationSummary(PING_3, 1, 1, true)
        ));
        when(userRepository.findAllById(List.of(VIEWER_ID, CREATOR_ID)))
                .thenReturn(List.of(user(VIEWER_ID, "Viewer"), user(CREATOR_ID, "Creator")));
        when(userProfileRepository.findAllById(List.of(VIEWER_ID, CREATOR_ID)))
                .thenReturn(List.of(profile(VIEWER_ID, "viewer"), profile(CREATOR_ID, "creator")));

        Slice<PingFeedItem> result = queryService.getActiveFeed(VIEWER_ID, PAGEABLE);

        assertThat(result.hasNext()).isTrue();
        assertThat(result.getContent()).hasSize(3);

        PingFeedItem item1 = result.getContent().get(0);
        assertThat(item1.pingId()).isEqualTo(PING_1);
        assertThat(item1.creator()).isEqualTo(new PingUserSummary(VIEWER_ID, "viewer", "Viewer"));
        assertThat(item1.visibleParticipantCount()).isEqualTo(1L);
        assertThat(item1.joinedByViewer()).isFalse();
        assertThat(item1.canJoin()).isFalse();

        PingFeedItem item2 = result.getContent().get(1);
        assertThat(item2.visibleParticipantCount()).isEqualTo(2L);
        assertThat(item2.joinedByViewer()).isFalse();
        assertThat(item2.canJoin()).isFalse();

        PingFeedItem item3 = result.getContent().get(2);
        assertThat(item3.visibleParticipantCount()).isEqualTo(2L);
        assertThat(item3.joinedByViewer()).isTrue();
        assertThat(item3.canJoin()).isFalse();

        verify(pingParticipantRepository, never()).countAuthoritativeOccupiedFriendSeats(any());
        verify(pingParticipantRepository, never()).countVisibleJoiners(any(), any());
        verify(pingParticipantRepository, never()).existsValidJoinedParticipation(any(), any());
    }

    @Test
    void getActiveFeed_failsClosedWhenExpectedSummaryOrCreatorMissing() {
        PingFeedCandidate candidate = feedCandidate(PING_1, CREATOR_ID, null);
        when(pingRepository.findAuthorizedActiveFeed(VIEWER_ID, NOW, PAGEABLE))
                .thenReturn(new SliceImpl<>(List.of(candidate), PAGEABLE, false));
        when(pingParticipantRepository.findParticipationSummaries(List.of(PING_1), VIEWER_ID))
                .thenReturn(List.of());

        assertThatThrownBy(() -> queryService.getActiveFeed(VIEWER_ID, PAGEABLE))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void getPingDetail_derivesCancelledPrecedenceAndBackwardClockSafety() {
        PingDetailCandidate cancelledAndPastExpiry = new PingDetailCandidate(
                PING_1,
                CREATOR_ID,
                "Coffee",
                PingCategory.COFFEE,
                "Cafe",
                "Note",
                PingAudienceType.ALL_FRIENDS,
                null,
                NOW.minusSeconds(10),
                5,
                PingStatus.CANCELLED,
                NOW.minusSeconds(30),
                NOW.minusSeconds(3600),
                NOW.minusSeconds(30)
        );
        when(pingRepository.findAuthorizedDetail(PING_1, VIEWER_ID, NOW))
                .thenReturn(Optional.of(cancelledAndPastExpiry));
        when(pingParticipantRepository.findParticipationSummaries(List.of(PING_1), VIEWER_ID))
                .thenReturn(List.of(new PingParticipationSummary(PING_1, 1, 1, true)));
        when(userRepository.findAllById(List.of(CREATOR_ID)))
                .thenReturn(List.of(user(CREATOR_ID, "Host")));
        when(userProfileRepository.findAllById(List.of(CREATOR_ID)))
                .thenReturn(List.of(profile(CREATOR_ID, "host")));

        PingDetail cancelledDetail = queryService.getPingDetail(VIEWER_ID, PING_1);
        assertThat(cancelledDetail.effectiveStatus()).isEqualTo(PingEffectiveStatus.CANCELLED);
        assertThat(cancelledDetail.canJoin()).isFalse();
        assertThat(cancelledDetail.joinedByViewer()).isTrue();
        assertThat(cancelledDetail.visibleParticipantCount()).isEqualTo(2L);

        PingDetailCandidate futureCreatedCreatorDetail = new PingDetailCandidate(
                PING_2,
                VIEWER_ID,
                "Future",
                PingCategory.STUDY,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                NOW.plusSeconds(3600),
                null,
                PingStatus.ACTIVE,
                null,
                NOW.plusSeconds(60),
                NOW.plusSeconds(60)
        );
        when(pingRepository.findAuthorizedDetail(PING_2, VIEWER_ID, NOW))
                .thenReturn(Optional.of(futureCreatedCreatorDetail));
        when(pingParticipantRepository.findParticipationSummaries(List.of(PING_2), VIEWER_ID))
                .thenReturn(List.of(new PingParticipationSummary(PING_2, 0, 0, false)));
        when(userRepository.findAllById(List.of(VIEWER_ID)))
                .thenReturn(List.of(user(VIEWER_ID, "Viewer")));
        when(userProfileRepository.findAllById(List.of(VIEWER_ID)))
                .thenReturn(List.of(profile(VIEWER_ID, "viewer")));

        PingDetail backwardClockDetail = queryService.getPingDetail(VIEWER_ID, PING_2);
        assertThat(backwardClockDetail.effectiveStatus()).isEqualTo(PingEffectiveStatus.ACTIVE);
        assertThat(backwardClockDetail.canJoin()).isFalse();
        assertThat(backwardClockDetail.visibleParticipantCount()).isEqualTo(1L);
    }

    @Test
    void getPingDetail_throwsPingNotAccessibleWhenAuthorizedCandidateEmpty() {
        when(pingRepository.findAuthorizedDetail(PING_1, VIEWER_ID, NOW))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> queryService.getPingDetail(VIEWER_ID, PING_1))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
        verifyNoInteractions(pingParticipantRepository, userRepository, userProfileRepository);
    }

    @Test
    void getParticipants_authorizesResourceFirstThenBatchLoadsPreservingOrder() {
        when(pingRepository.findAuthorizedDetail(PING_1, VIEWER_ID, NOW))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> queryService.getParticipants(VIEWER_ID, PING_1, PAGEABLE))
                .isInstanceOf(PingException.class)
                .extracting("reason")
                .isEqualTo(PingFailureReason.PING_NOT_ACCESSIBLE);
        verifyNoInteractions(pingParticipantRepository, userRepository, userProfileRepository);

        PingDetailCandidate authorized = new PingDetailCandidate(
                PING_1,
                CREATOR_ID,
                "Lunch",
                PingCategory.FOOD,
                null,
                null,
                PingAudienceType.ALL_FRIENDS,
                null,
                NOW.plusSeconds(3600),
                null,
                PingStatus.ACTIVE,
                null,
                NOW.minusSeconds(60),
                NOW.minusSeconds(60)
        );
        when(pingRepository.findAuthorizedDetail(PING_1, VIEWER_ID, NOW))
                .thenReturn(Optional.of(authorized));
        when(pingParticipantRepository.countVisibleJoiners(PING_1, VIEWER_ID))
                .thenReturn(2L);
        when(pingParticipantRepository.findVisibleJoinerUserIds(PING_1, VIEWER_ID, PAGEABLE))
                .thenReturn(new SliceImpl<>(List.of(OTHER_ID, VIEWER_ID), PAGEABLE, false));
        when(userRepository.findAllById(List.of(CREATOR_ID, OTHER_ID, VIEWER_ID)))
                .thenReturn(List.of(
                        user(VIEWER_ID, "Viewer"),
                        user(CREATOR_ID, "Creator"),
                        user(OTHER_ID, "Other")
                ));
        when(userProfileRepository.findAllById(List.of(CREATOR_ID, OTHER_ID, VIEWER_ID)))
                .thenReturn(List.of(
                        profile(VIEWER_ID, "viewer"),
                        profile(CREATOR_ID, "creator"),
                        profile(OTHER_ID, "other")
                ));

        PingParticipantsPage page = queryService.getParticipants(VIEWER_ID, PING_1, PAGEABLE);

        assertThat(page.creator()).isEqualTo(new PingUserSummary(CREATOR_ID, "creator", "Creator"));
        assertThat(page.visibleParticipantCount()).isEqualTo(3L);
        assertThat(page.participants().getContent()).containsExactly(
                new PingUserSummary(OTHER_ID, "other", "Other"),
                new PingUserSummary(VIEWER_ID, "viewer", "Viewer")
        );
        assertThat(page.participants().hasNext()).isFalse();
    }

    @Test
    void incompatibleTransactionAndInvalidPageable_failClosed() {
        clearTransactionSynchronization();
        assertThatThrownBy(() -> queryService.getActiveFeed(VIEWER_ID, PAGEABLE))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        assertThatThrownBy(() -> queryService.getPingDetail(VIEWER_ID, PING_1))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        assertThatThrownBy(() -> queryService.getActiveFeed(VIEWER_ID, PAGEABLE))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(null);
        assertThatThrownBy(() -> queryService.getParticipants(VIEWER_ID, PING_1, PAGEABLE))
                .isInstanceOf(IllegalTransactionStateException.class);

        verifyNoInteractions(pingRepository, pingParticipantRepository, userRepository, userProfileRepository);
        clearTransactionSynchronization();

        assertThatThrownBy(() -> queryService.getActiveFeed(VIEWER_ID, Pageable.unpaged()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> queryService.getActiveFeed(
                VIEWER_ID,
                PageRequest.of(0, 51)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> queryService.getParticipants(
                VIEWER_ID,
                PING_1,
                PageRequest.of(0, 20, Sort.by("createdAt"))
        )).isInstanceOf(IllegalArgumentException.class);
    }

    private static PingFeedCandidate feedCandidate(
            UUID pingId,
            UUID creatorId,
            Integer maxParticipants
    ) {
        return new PingFeedCandidate(
                pingId,
                creatorId,
                "Coffee",
                PingCategory.COFFEE,
                "Cafe",
                PingAudienceType.ALL_FRIENDS,
                null,
                NOW.plusSeconds(3600),
                NOW.minusSeconds(60),
                maxParticipants
        );
    }

    private static User user(UUID id, String displayName) {
        return new User(
                id,
                id.toString() + "@ping.test",
                "hash",
                displayName,
                NOW.minusSeconds(3600),
                NOW.minusSeconds(3600),
                NOW.minusSeconds(3600)
        );
    }

    private static UserProfile profile(UUID userId, String username) {
        return UserProfile.create(
                userId,
                username,
                NOW.minusSeconds(3600)
        );
    }
}
