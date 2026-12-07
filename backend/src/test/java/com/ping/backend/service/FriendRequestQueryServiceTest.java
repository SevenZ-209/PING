package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import com.ping.backend.repository.FriendRequestRepository;
import com.ping.backend.repository.PendingFriendRequestCandidate;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.FriendRequestSummary;
import com.ping.backend.validation.UserDiscoveryPageableValidator;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FriendRequestQueryServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");
    private static final UUID ACTOR_ID = uuid(1);
    private static final UUID FIRST_USER_ID = uuid(2);
    private static final UUID SECOND_USER_ID = uuid(3);
    private static final UUID FIRST_REQUEST_ID = uuid(10);
    private static final UUID SECOND_REQUEST_ID = uuid(11);
    private static final Pageable PAGEABLE = PageRequest.of(0, 2);

    @Mock
    private UserRepository userRepository;

    @Mock
    private UserProfileRepository userProfileRepository;

    @Mock
    private FriendRequestRepository friendRequestRepository;

    private FriendRequestQueryService service;

    @BeforeEach
    void setUp() {
        service = new FriendRequestQueryService(
                userRepository,
                userProfileRepository,
                friendRequestRepository,
                new UserDiscoveryPageableValidator()
        );
    }

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.clear();
    }

    @Test
    void getIncomingRequests_batchEnrichesPreservesOrderAndMetadata() {
        eligibleActor();
        when(friendRequestRepository.findVisibleIncomingPending(
                ACTOR_ID,
                PAGEABLE
        )).thenReturn(new SliceImpl<>(
                List.of(
                        new PendingFriendRequestCandidate(
                                SECOND_REQUEST_ID,
                                SECOND_USER_ID,
                                NOW.plusSeconds(10)
                        ),
                        new PendingFriendRequestCandidate(
                                FIRST_REQUEST_ID,
                                FIRST_USER_ID,
                                NOW
                        )
                ),
                PAGEABLE,
                true
        ));
        when(userRepository.findAllById(List.of(SECOND_USER_ID, FIRST_USER_ID)))
                .thenReturn(List.of(
                        user(FIRST_USER_ID, true, "First User"),
                        user(SECOND_USER_ID, true, "Second User")
                ));
        when(userProfileRepository.findAllById(
                List.of(SECOND_USER_ID, FIRST_USER_ID)
        )).thenReturn(List.of(
                profile(FIRST_USER_ID, "first_user"),
                profile(SECOND_USER_ID, "second_user")
        ));

        Slice<FriendRequestSummary> result = service.getIncomingRequests(
                ACTOR_ID,
                PAGEABLE
        );

        assertThat(result.getContent()).containsExactly(
                new FriendRequestSummary(
                        SECOND_REQUEST_ID,
                        SECOND_USER_ID,
                        "second_user",
                        "Second User",
                        NOW.plusSeconds(10)
                ),
                new FriendRequestSummary(
                        FIRST_REQUEST_ID,
                        FIRST_USER_ID,
                        "first_user",
                        "First User",
                        NOW
                )
        );
        assertThat(result.getPageable()).isEqualTo(PAGEABLE);
        assertThat(result.hasNext()).isTrue();
        verify(friendRequestRepository, never())
                .findVisibleOutgoingPending(any(), any());
    }

    @Test
    void getOutgoingRequests_mapsCounterpartAndDistinctBatchIds() {
        eligibleActor();
        when(friendRequestRepository.findVisibleOutgoingPending(
                ACTOR_ID,
                PAGEABLE
        )).thenReturn(new SliceImpl<>(
                List.of(new PendingFriendRequestCandidate(
                        FIRST_REQUEST_ID,
                        FIRST_USER_ID,
                        NOW
                )),
                PAGEABLE,
                false
        ));
        when(userRepository.findAllById(List.of(FIRST_USER_ID)))
                .thenReturn(List.of(user(FIRST_USER_ID, true, "Recipient")));
        when(userProfileRepository.findAllById(List.of(FIRST_USER_ID)))
                .thenReturn(List.of(profile(FIRST_USER_ID, "recipient_user")));

        Slice<FriendRequestSummary> result = service.getOutgoingRequests(
                ACTOR_ID,
                PAGEABLE
        );

        assertThat(result.getContent()).containsExactly(
                new FriendRequestSummary(
                        FIRST_REQUEST_ID,
                        FIRST_USER_ID,
                        "recipient_user",
                        "Recipient",
                        NOW
                )
        );
        assertThat(result.hasNext()).isFalse();
        verify(friendRequestRepository, never())
                .findVisibleIncomingPending(any(), any());
    }

    @Test
    void emptyCandidatePage_skipsBatchEnrichmentQueries() {
        eligibleActor();
        when(friendRequestRepository.findVisibleIncomingPending(
                ACTOR_ID,
                PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));
        when(friendRequestRepository.findVisibleOutgoingPending(
                ACTOR_ID,
                PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));

        Slice<FriendRequestSummary> incoming = service.getIncomingRequests(
                ACTOR_ID,
                PAGEABLE
        );
        Slice<FriendRequestSummary> outgoing = service.getOutgoingRequests(
                ACTOR_ID,
                PAGEABLE
        );

        assertThat(incoming.getContent()).isEmpty();
        assertThat(incoming.getPageable()).isEqualTo(PAGEABLE);
        assertThat(incoming.hasNext()).isFalse();
        assertThat(outgoing.getContent()).isEmpty();
        assertThat(outgoing.getPageable()).isEqualTo(PAGEABLE);
        assertThat(outgoing.hasNext()).isFalse();
        verify(userRepository, never()).findAllById(any());
        verify(userProfileRepository, never()).findAllById(any());
    }

    @Test
    void actorEligibility_rejectsMissingUnverifiedAndNonOnboardedActors() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(user(ACTOR_ID, false, "Actor")))
                .thenReturn(Optional.of(user(ACTOR_ID, true, "Actor")));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(false);

        assertIneligible(() -> service.getIncomingRequests(ACTOR_ID, PAGEABLE));
        assertIneligible(() -> service.getOutgoingRequests(ACTOR_ID, PAGEABLE));
        assertIneligible(() -> service.getIncomingRequests(ACTOR_ID, PAGEABLE));

        verifyNoInteractions(friendRequestRepository);
    }

    @Test
    void paginationValidation_rejectsUnsupportedPageableBeforeRepositories() {
        assertThatNullPointerException()
                .isThrownBy(() -> service.getIncomingRequests(null, PAGEABLE))
                .withMessage("actorId is required");
        assertThatNullPointerException()
                .isThrownBy(() -> service.getIncomingRequests(ACTOR_ID, null))
                .withMessage("pageable is required");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.getIncomingRequests(
                        ACTOR_ID,
                        Pageable.unpaged()
                ));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.getOutgoingRequests(
                        ACTOR_ID,
                        PageRequest.of(0, 2, Sort.by("createdAt"))
                ));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.getIncomingRequests(
                        ACTOR_ID,
                        PageRequest.of(0, 51)
                ));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> service.getOutgoingRequests(
                        ACTOR_ID,
                        PageRequest.of(201, 50)
                ));

        verifyNoInteractions(
                userRepository,
                userProfileRepository,
                friendRequestRepository
        );
    }

    @Test
    void missingOrInconsistentEnrichment_failsSafelyWithoutDroppingRows() {
        eligibleActor();
        PendingFriendRequestCandidate candidate =
                new PendingFriendRequestCandidate(
                        FIRST_REQUEST_ID,
                        FIRST_USER_ID,
                        NOW
                );
        when(friendRequestRepository.findVisibleIncomingPending(
                ACTOR_ID,
                PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(candidate), PAGEABLE, false));

        when(userRepository.findAllById(List.of(FIRST_USER_ID)))
                .thenReturn(List.of());
        when(userProfileRepository.findAllById(List.of(FIRST_USER_ID)))
                .thenReturn(List.of(profile(FIRST_USER_ID, "first_user")));
        assertThatThrownBy(() -> service.getIncomingRequests(ACTOR_ID, PAGEABLE))
                .isInstanceOf(IllegalStateException.class);

        when(userRepository.findAllById(List.of(FIRST_USER_ID)))
                .thenReturn(List.of(user(FIRST_USER_ID, false, "Unverified")));
        assertThatThrownBy(() -> service.getIncomingRequests(ACTOR_ID, PAGEABLE))
                .isInstanceOf(IllegalStateException.class);

        when(userRepository.findAllById(List.of(FIRST_USER_ID)))
                .thenReturn(List.of(user(FIRST_USER_ID, true, "Verified")));
        when(userProfileRepository.findAllById(List.of(FIRST_USER_ID)))
                .thenReturn(List.of());
        assertThatThrownBy(() -> service.getIncomingRequests(ACTOR_ID, PAGEABLE))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void transactionGuard_acceptsCompatibleAndRejectsIncompatibleTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_REPEATABLE_READ
        );
        eligibleActor();
        when(friendRequestRepository.findVisibleIncomingPending(
                ACTOR_ID,
                PAGEABLE
        )).thenReturn(new SliceImpl<>(List.of(), PAGEABLE, false));

        assertThat(service.getIncomingRequests(ACTOR_ID, PAGEABLE)).isEmpty();

        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        assertThatThrownBy(() -> service.getIncomingRequests(ACTOR_ID, PAGEABLE))
                .isInstanceOf(IllegalTransactionStateException.class);

        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        TransactionSynchronizationManager.setCurrentTransactionIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
        assertThatThrownBy(() -> service.getOutgoingRequests(ACTOR_ID, PAGEABLE))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    private void eligibleActor() {
        when(userRepository.findById(ACTOR_ID))
                .thenReturn(Optional.of(user(ACTOR_ID, true, "Actor")));
        when(userProfileRepository.existsById(ACTOR_ID)).thenReturn(true);
    }

    private void assertIneligible(Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        FriendRequestException.class,
                        exception -> assertThat(exception.getReason())
                                .isEqualTo(
                                        FriendRequestFailureReason
                                                .ACTOR_NOT_ELIGIBLE
                                )
                );
    }

    private User user(UUID id, boolean verified, String displayName) {
        return new User(
                id,
                id + "@example.com",
                "password-hash",
                displayName,
                NOW,
                NOW,
                verified ? NOW : null
        );
    }

    private UserProfile profile(UUID userId, String username) {
        return UserProfile.create(userId, username, NOW);
    }

    private static UUID uuid(long value) {
        return new UUID(0L, value);
    }
}
