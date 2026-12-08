package com.ping.backend.service;

import com.ping.backend.entity.PingAudienceType;
import com.ping.backend.entity.PingParticipantStatus;
import com.ping.backend.entity.PingStatus;
import com.ping.backend.entity.UserPair;
import com.ping.backend.exception.CurrentUserNotFoundException;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.PingHeader;
import com.ping.backend.repository.PingLockContentionException;
import com.ping.backend.repository.PingParticipantRepository;
import com.ping.backend.repository.PingParticipantState;
import com.ping.backend.repository.PingRecipientRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.service.model.PingAudienceAuthorization;
import com.ping.backend.service.model.ProtectiveParticipationAssessment;
import com.ping.backend.service.model.ProtectiveParticipationStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PingAccessAuthorizationServiceTest {

    private static final UUID PING_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID CREATOR_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID FRIEND_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID F1 = UUID.fromString("00000000-0000-0000-0000-000000000201");
    private static final UUID F2 = UUID.fromString("00000000-0000-0000-0000-000000000202");
    private static final UUID PARTICIPANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000301");
    private static final Instant EXPIRES_AT = Instant.parse("2026-06-01T14:00:00Z");

    @Mock
    private PingActorAuthorizationService actorAuthorizationService;

    @Mock
    private PingRecipientRepository pingRecipientRepository;

    @Mock
    private PingParticipantRepository pingParticipantRepository;

    @Mock
    private FriendshipRepository friendshipRepository;

    @Mock
    private UserBlockRepository userBlockRepository;

    private PingAccessAuthorizationService service;

    @BeforeEach
    void setUp() {
        service = new PingAccessAuthorizationService(
                actorAuthorizationService,
                pingRecipientRepository,
                pingParticipantRepository,
                friendshipRepository,
                userBlockRepository
        );
    }

    @Test
    void authorizePreLockAudience_creatorDoesNotManufactureFriendshipOrParticipant() {
        PingHeader header = header(PingAudienceType.ALL_FRIENDS);

        Optional<PingAudienceAuthorization> result =
                service.authorizePreLockAudience(header, CREATOR_ID);

        assertThat(result).contains(
                PingAudienceAuthorization.creator(PING_ID, CREATOR_ID, PingAudienceType.ALL_FRIENDS)
        );
        verifyNoInteractions(
                actorAuthorizationService,
                friendshipRepository,
                pingRecipientRepository,
                pingParticipantRepository,
                userBlockRepository
        );
    }

    @Test
    void authorizePreLockAudience_allFriendsEnforcesHostEligibilityBlocksAndActiveFriendship() {
        PingHeader header = header(PingAudienceType.ALL_FRIENDS);
        UserPair pair = UserPair.of(CREATOR_ID, FRIEND_ID);

        when(actorAuthorizationService.isHostSociallyEligible(CREATOR_ID)).thenReturn(false);
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).isEmpty();
        verifyNoInteractions(friendshipRepository, userBlockRepository);

        when(actorAuthorizationService.isHostSociallyEligible(CREATOR_ID)).thenReturn(true);
        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(true);
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).isEmpty();

        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(false);
        when(friendshipRepository.findActiveFriendshipIdByPair(pair)).thenReturn(Optional.empty());
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).isEmpty();

        when(friendshipRepository.findActiveFriendshipIdByPair(pair)).thenReturn(Optional.of(F1));
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).contains(
                PingAudienceAuthorization.friend(PING_ID, CREATOR_ID, PingAudienceType.ALL_FRIENDS, F1)
        );
    }

    @Test
    void authorizePreLockAudience_selectedFriendsPinsExactInvitationAndRejectsMissingEndedOrBlocked() {
        PingHeader header = header(PingAudienceType.SELECTED_FRIENDS);
        when(actorAuthorizationService.isHostSociallyEligible(CREATOR_ID)).thenReturn(true);

        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(true);
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).isEmpty();

        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(false);
        when(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(PING_ID, FRIEND_ID))
                .thenReturn(Optional.empty());
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).isEmpty();

        when(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(PING_ID, FRIEND_ID))
                .thenReturn(Optional.of(F1));
        when(pingRecipientRepository.existsValidInvitation(PING_ID, CREATOR_ID, FRIEND_ID))
                .thenReturn(false);
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).isEmpty();

        when(pingRecipientRepository.existsValidInvitation(PING_ID, CREATOR_ID, FRIEND_ID))
                .thenReturn(true);
        assertThat(service.authorizePreLockAudience(header, FRIEND_ID)).contains(
                PingAudienceAuthorization.friend(PING_ID, CREATOR_ID, PingAudienceType.SELECTED_FRIENDS, F1)
        );
    }

    @Test
    void pinnedGenerationRevalidation_neverSilentlySubstitutesF2ForEndedF1() {
        UserPair pair = UserPair.of(CREATOR_ID, FRIEND_ID);

        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(false);
        when(friendshipRepository.findActiveFriendshipIdByPair(pair)).thenReturn(Optional.of(F2));
        assertThat(service.isPinnedRelationshipActiveAndUnblocked(CREATOR_ID, FRIEND_ID, F1)).isFalse();

        when(friendshipRepository.findActiveFriendshipIdByPair(pair)).thenReturn(Optional.of(F1));
        assertThat(service.isPinnedRelationshipActiveAndUnblocked(CREATOR_ID, FRIEND_ID, F1)).isTrue();

        when(friendshipRepository.lockActiveOwnedFriendshipIdForShare(F1, pair))
                .thenReturn(Optional.empty());
        assertThat(service.lockAndVerifyPinnedGeneration(CREATOR_ID, FRIEND_ID, F1)).isFalse();

        when(friendshipRepository.lockActiveOwnedFriendshipIdForShare(F1, pair))
                .thenReturn(Optional.of(F1));
        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(true);
        assertThat(service.lockAndVerifyPinnedGeneration(CREATOR_ID, FRIEND_ID, F1)).isFalse();

        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(false);
        assertThat(service.lockAndVerifyPinnedGeneration(CREATOR_ID, FRIEND_ID, F1)).isTrue();
    }

    @Test
    void lockAndAuthorizeJoinRelationship_enforcesLockContentionHostAndSelectedInvitation() {
        PingHeader selected = header(PingAudienceType.SELECTED_FRIENDS);
        UserPair pair = UserPair.of(CREATOR_ID, FRIEND_ID);

        assertThat(service.lockAndAuthorizeJoinRelationship(selected, CREATOR_ID, F1)).isFalse();

        when(friendshipRepository.lockActiveOwnedFriendshipIdForShare(F1, pair))
                .thenThrow(new PingLockContentionException(new SQLException("busy", "55P03")))
                .thenReturn(Optional.of(F1));
        assertThatThrownBy(() -> service.lockAndAuthorizeJoinRelationship(selected, FRIEND_ID, F1))
                .isInstanceOf(PingLockContentionException.class);
        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(false);
        when(actorAuthorizationService.isHostSociallyEligible(CREATOR_ID)).thenReturn(false);
        assertThat(service.lockAndAuthorizeJoinRelationship(selected, FRIEND_ID, F1)).isFalse();

        when(actorAuthorizationService.isHostSociallyEligible(CREATOR_ID)).thenReturn(true);
        when(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(PING_ID, FRIEND_ID))
                .thenReturn(Optional.of(F2));
        assertThat(service.lockAndAuthorizeJoinRelationship(selected, FRIEND_ID, F1)).isFalse();

        when(pingRecipientRepository.findRawFriendshipIdByPingIdAndRecipientId(PING_ID, FRIEND_ID))
                .thenReturn(Optional.of(F1));
        assertThat(service.lockAndAuthorizeJoinRelationship(selected, FRIEND_ID, F1)).isTrue();
    }

    @Test
    void protectiveParticipation_distinguishesStatesAndNeverRequiresSocialEligibility() {
        doThrow(new CurrentUserNotFoundException())
                .when(actorAuthorizationService).requireExistingActor(FRIEND_ID);
        assertThatThrownBy(() -> service.assessProtectiveParticipation(PING_ID, CREATOR_ID, FRIEND_ID))
                .isInstanceOf(CurrentUserNotFoundException.class);

        doNothing().when(actorAuthorizationService).requireExistingActor(FRIEND_ID);
        when(pingParticipantRepository.findRawParticipationState(PING_ID, FRIEND_ID))
                .thenReturn(Optional.empty());
        assertThat(service.assessProtectiveParticipation(PING_ID, CREATOR_ID, FRIEND_ID).status())
                .isEqualTo(ProtectiveParticipationStatus.MISSING);

        when(pingParticipantRepository.findRawParticipationState(PING_ID, FRIEND_ID))
                .thenReturn(Optional.of(new PingParticipantState(PARTICIPANT_ID, F1, PingParticipantStatus.JOINED)));
        when(pingParticipantRepository.existsValidParticipationForProtectiveLeave(PING_ID, FRIEND_ID))
                .thenReturn(false);
        assertThat(service.assessProtectiveParticipation(PING_ID, CREATOR_ID, FRIEND_ID))
                .isEqualTo(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.REVOKED,
                        PARTICIPANT_ID,
                        F1
                ));

        when(pingParticipantRepository.existsValidParticipationForProtectiveLeave(PING_ID, FRIEND_ID))
                .thenReturn(true);
        assertThat(service.assessProtectiveParticipation(PING_ID, CREATOR_ID, FRIEND_ID))
                .isEqualTo(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.VALID_JOINED,
                        PARTICIPANT_ID,
                        F1
                ));

        when(pingParticipantRepository.findRawParticipationState(PING_ID, FRIEND_ID))
                .thenReturn(Optional.of(new PingParticipantState(PARTICIPANT_ID, F1, PingParticipantStatus.LEFT)));
        assertThat(service.assessProtectiveParticipation(PING_ID, CREATOR_ID, FRIEND_ID))
                .isEqualTo(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.VALID_LEFT,
                        PARTICIPANT_ID,
                        F1
                ));

        verify(actorAuthorizationService, org.mockito.Mockito.never()).requireSociallyEligibleActor(FRIEND_ID);
        verify(actorAuthorizationService, org.mockito.Mockito.never()).isHostSociallyEligible(CREATOR_ID);
    }

    @Test
    void lockAndRevalidateProtectiveParticipation_rejectsChangedGenerationOrRevocation() {
        UserPair pair = UserPair.of(CREATOR_ID, FRIEND_ID);
        doNothing().when(actorAuthorizationService).requireExistingActor(FRIEND_ID);

        when(pingParticipantRepository.findRawParticipationState(PING_ID, FRIEND_ID))
                .thenReturn(Optional.of(new PingParticipantState(PARTICIPANT_ID, F2, PingParticipantStatus.JOINED)));
        assertThat(service.lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR_ID, FRIEND_ID, F1))
                .isEqualTo(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.REVOKED,
                        PARTICIPANT_ID,
                        F1
                ));

        when(pingParticipantRepository.findRawParticipationState(PING_ID, FRIEND_ID))
                .thenReturn(Optional.of(new PingParticipantState(PARTICIPANT_ID, F1, PingParticipantStatus.JOINED)));
        when(friendshipRepository.lockActiveOwnedFriendshipIdForShare(F1, pair))
                .thenReturn(Optional.of(F1));
        when(userBlockRepository.existsEitherDirection(CREATOR_ID, FRIEND_ID)).thenReturn(false);
        assertThat(service.lockAndRevalidateProtectiveParticipation(PING_ID, CREATOR_ID, FRIEND_ID, F1))
                .isEqualTo(new ProtectiveParticipationAssessment(
                        ProtectiveParticipationStatus.VALID_JOINED,
                        PARTICIPANT_ID,
                        F1
                ));
    }

    private static PingHeader header(PingAudienceType audienceType) {
        return new PingHeader(
                PING_ID,
                CREATOR_ID,
                audienceType,
                PingStatus.ACTIVE,
                EXPIRES_AT,
                4
        );
    }
}
