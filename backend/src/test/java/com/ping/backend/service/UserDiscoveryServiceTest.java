package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.exception.UserDiscoveryException;
import com.ping.backend.exception.UserDiscoveryFailureReason;
import com.ping.backend.exception.UserSearchInputException;
import com.ping.backend.exception.UserSearchInputFailureReason;
import com.ping.backend.repository.FriendRequestParticipants;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.repository.UserSearchCriteria;
import com.ping.backend.service.model.DiscoveryCandidate;
import com.ping.backend.service.model.DiscoveryResult;
import com.ping.backend.service.model.RelationshipContext;
import com.ping.backend.validation.UserDiscoveryPageableValidator;
import com.ping.backend.validation.UserSearchInputNormalizer;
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
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserDiscoveryServiceTest {

    private static final UUID VIEWER_ID = new UUID(0, 1);
    private static final UUID NONE_ID = new UUID(0, 2);
    private static final UUID FRIEND_ID = new UUID(0, 3);
    private static final UUID OUTGOING_ID = new UUID(0, 4);
    private static final UUID INCOMING_ID = new UUID(0, 5);
    private static final Instant NOW = Instant.parse("2026-12-04T00:00:00Z");

    @Mock
    private UserRepository userRepository;
    @Mock
    private UserProfileRepository userProfileRepository;
    @Mock
    private FriendshipRepository friendshipRepository;
    @Mock
    private FriendRequestRepository friendRequestRepository;
    @Mock
    private UserSearchInputNormalizer inputNormalizer;

    private UserDiscoveryService service;

    @BeforeEach
    void setUp() {
        service = new UserDiscoveryService(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                friendRequestRepository,
                inputNormalizer,
                new UserDiscoveryPageableValidator()
        );
    }

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void searchUsers_mapsAllContextsAndPreservesSliceMetadataAndOrder() {
        Pageable pageable = PageRequest.of(1, 4);
        UserSearchCriteria criteria = UserSearchCriteria.ordinary(
                null,
                "match"
        );
        List<DiscoveryCandidate> candidates = List.of(
                candidate(NONE_ID, "a"),
                candidate(FRIEND_ID, "b"),
                candidate(OUTGOING_ID, "c"),
                candidate(INCOMING_ID, "d")
        );
        stubEligibleViewer();
        when(inputNormalizer.normalize("match")).thenReturn(criteria);
        when(userRepository.searchCandidates(VIEWER_ID, criteria, pageable))
                .thenReturn(new SliceImpl<>(candidates, pageable, true));
        when(friendshipRepository.findActiveFriendIds(
                VIEWER_ID,
                Set.of(NONE_ID, FRIEND_ID, OUTGOING_ID, INCOMING_ID)
        )).thenReturn(Set.of(FRIEND_ID));
        when(friendRequestRepository.findPendingParticipants(
                VIEWER_ID,
                Set.of(NONE_ID, FRIEND_ID, OUTGOING_ID, INCOMING_ID)
        )).thenReturn(List.of(
                new FriendRequestParticipants(VIEWER_ID, OUTGOING_ID),
                new FriendRequestParticipants(INCOMING_ID, VIEWER_ID)
        ));

        Slice<DiscoveryResult> result = service.searchUsers(
                VIEWER_ID,
                "match",
                pageable
        );

        assertThat(result.getPageable()).isEqualTo(pageable);
        assertThat(result.hasNext()).isTrue();
        assertThat(result.getContent())
                .extracting(DiscoveryResult::userId)
                .containsExactly(NONE_ID, FRIEND_ID, OUTGOING_ID, INCOMING_ID);
        assertThat(result.getContent())
                .extracting(DiscoveryResult::relationshipContext)
                .containsExactly(
                        RelationshipContext.NONE,
                        RelationshipContext.FRIEND,
                        RelationshipContext.OUTGOING_PENDING,
                        RelationshipContext.INCOMING_PENDING
                );
    }

    @Test
    void searchUsers_rejectsMissingUnverifiedAndNonOnboardedViewer() {
        Pageable pageable = PageRequest.of(0, 10);
        UserSearchCriteria criteria = UserSearchCriteria.empty();
        when(inputNormalizer.normalize(" ")).thenReturn(criteria);
        when(userRepository.findById(VIEWER_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(user(false)))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.existsById(VIEWER_ID)).thenReturn(false);

        for (int attempt = 0; attempt < 3; attempt++) {
            assertReason(() -> service.searchUsers(
                    VIEWER_ID,
                    " ",
                    pageable
            ));
        }

        verify(userRepository, never()).searchCandidates(any(), any(), any());
        verifyNoInteractions(friendshipRepository, friendRequestRepository);
    }

    @Test
    void searchUsers_emptyCriteriaStillChecksEligibilityThenSkipsSearch() {
        Pageable pageable = PageRequest.of(0, 10);
        when(inputNormalizer.normalize("")).thenReturn(
                UserSearchCriteria.empty()
        );
        stubEligibleViewer();

        Slice<DiscoveryResult> result = service.searchUsers(
                VIEWER_ID,
                "",
                pageable
        );

        assertThat(result).isEmpty();
        assertThat(result.getPageable()).isEqualTo(pageable);
        verify(userRepository, never()).searchCandidates(any(), any(), any());
        verifyNoInteractions(friendshipRepository, friendRequestRepository);
    }

    @Test
    void searchUsers_propagatesInputFailureBeforeDatabaseReads() {
        UserSearchInputException failure = new UserSearchInputException(
                UserSearchInputFailureReason.QUERY_TOO_LONG
        );
        when(inputNormalizer.normalize("too long")).thenThrow(failure);

        assertThatThrownBy(() -> service.searchUsers(
                VIEWER_ID,
                "too long",
                PageRequest.of(0, 10)
        )).isSameAs(failure);

        verifyNoInteractions(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                friendRequestRepository
        );
    }

    @Test
    void searchUsers_rejectsInvalidPaginationBeforeEligibilityReads() {
        when(inputNormalizer.normalize("match")).thenReturn(
                UserSearchCriteria.ordinary(null, "match")
        );

        assertThatThrownBy(() -> service.searchUsers(
                VIEWER_ID,
                "match",
                PageRequest.of(0, 51)
        )).isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(
                userRepository,
                userProfileRepository,
                friendshipRepository,
                friendRequestRepository
        );
    }

    @Test
    void searchUsers_emptyCandidateSliceSkipsRelationshipQueries() {
        Pageable pageable = PageRequest.of(0, 10);
        UserSearchCriteria criteria = UserSearchCriteria.ordinary(
                null,
                "absent"
        );
        stubEligibleViewer();
        when(inputNormalizer.normalize("absent")).thenReturn(criteria);
        when(userRepository.searchCandidates(VIEWER_ID, criteria, pageable))
                .thenReturn(new SliceImpl<>(List.of(), pageable, false));

        Slice<DiscoveryResult> result = service.searchUsers(
                VIEWER_ID,
                "absent",
                pageable
        );

        assertThat(result).isEmpty();
        verifyNoInteractions(friendshipRepository, friendRequestRepository);
    }

    @Test
    void searchUsers_restrictsEnrichmentToReturnedPageCandidateIds() {
        Pageable pageable = PageRequest.of(0, 1);
        UserSearchCriteria criteria = UserSearchCriteria.ordinary(
                null,
                "match"
        );
        stubEligibleViewer();
        when(inputNormalizer.normalize("match")).thenReturn(criteria);
        when(userRepository.searchCandidates(VIEWER_ID, criteria, pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(candidate(NONE_ID, "only")),
                        pageable,
                        true
                ));
        when(friendshipRepository.findActiveFriendIds(
                VIEWER_ID,
                Set.of(NONE_ID)
        )).thenReturn(Set.of());
        when(friendRequestRepository.findPendingParticipants(
                VIEWER_ID,
                Set.of(NONE_ID)
        )).thenReturn(List.of());

        Slice<DiscoveryResult> result = service.searchUsers(
                VIEWER_ID,
                "match",
                pageable
        );

        assertThat(result.getContent()).hasSize(1);
        assertThat(result.hasNext()).isTrue();
        verify(friendshipRepository).findActiveFriendIds(
                VIEWER_ID,
                Set.of(NONE_ID)
        );
        verify(friendRequestRepository).findPendingParticipants(
                VIEWER_ID,
                Set.of(NONE_ID)
        );
    }

    @Test
    void searchUsers_rejectsContradictoryRelationshipData() {
        Pageable pageable = PageRequest.of(0, 10);
        UserSearchCriteria criteria = UserSearchCriteria.ordinary(
                null,
                "match"
        );
        stubEligibleViewer();
        when(inputNormalizer.normalize("match")).thenReturn(criteria);
        when(userRepository.searchCandidates(VIEWER_ID, criteria, pageable))
                .thenReturn(new SliceImpl<>(
                        List.of(candidate(FRIEND_ID, "friend")),
                        pageable,
                        false
                ));
        when(friendshipRepository.findActiveFriendIds(
                VIEWER_ID,
                Set.of(FRIEND_ID)
        )).thenReturn(Set.of(FRIEND_ID));
        when(friendRequestRepository.findPendingParticipants(
                VIEWER_ID,
                Set.of(FRIEND_ID)
        )).thenReturn(List.of(
                new FriendRequestParticipants(VIEWER_ID, FRIEND_ID)
        ));

        assertThatThrownBy(() -> service.searchUsers(
                VIEWER_ID,
                "match",
                pageable
        )).isInstanceOf(IllegalStateException.class)
                .hasMessage("Contradictory relationship data");
    }

    @Test
    void searchUsers_rejectsIncompatibleCallerTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        assertThatThrownBy(() -> service.searchUsers(
                VIEWER_ID,
                "match",
                PageRequest.of(0, 10)
        )).isInstanceOf(IllegalTransactionStateException.class);

        verifyNoInteractions(
                inputNormalizer,
                userRepository,
                userProfileRepository,
                friendshipRepository,
                friendRequestRepository
        );
    }

    @Test
    void searchUsers_requiresInputs() {
        assertThatThrownBy(() -> service.searchUsers(
                null,
                "match",
                PageRequest.of(0, 10)
        )).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.searchUsers(
                VIEWER_ID,
                null,
                PageRequest.of(0, 10)
        )).isInstanceOf(NullPointerException.class);
    }

    private void stubEligibleViewer() {
        when(userRepository.findById(VIEWER_ID))
                .thenReturn(Optional.of(user(true)));
        when(userProfileRepository.existsById(VIEWER_ID)).thenReturn(true);
    }

    private User user(boolean verified) {
        return new User(
                VIEWER_ID,
                "viewer@example.com",
                "password-hash",
                "Viewer",
                NOW,
                NOW,
                verified ? NOW : null
        );
    }

    private DiscoveryCandidate candidate(UUID id, String username) {
        return new DiscoveryCandidate(
                id,
                username,
                "Display " + username,
                username.equals("b") ? "avatars/b" : null
        );
    }

    private void assertReason(ThrowingCall operation) {
        assertThatThrownBy(operation::invoke)
                .isInstanceOfSatisfying(
                        UserDiscoveryException.class,
                        failure -> assertThat(failure.getReason())
                                .isEqualTo(
                                        UserDiscoveryFailureReason
                                                .ACTOR_NOT_ELIGIBLE
                                )
                );
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void invoke();
    }
}
