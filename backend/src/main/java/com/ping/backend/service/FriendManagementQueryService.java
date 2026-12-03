package com.ping.backend.service;

import com.ping.backend.entity.User;
import com.ping.backend.entity.UserPair;
import com.ping.backend.entity.UserProfile;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import com.ping.backend.repository.FriendshipRepository;
import com.ping.backend.repository.UserBlockRepository;
import com.ping.backend.repository.UserProfileRepository;
import com.ping.backend.repository.UserRepository;
import com.ping.backend.service.model.BlockedUserSummary;
import com.ping.backend.service.model.FriendSummary;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class FriendManagementQueryService {

    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final FriendshipRepository friendshipRepository;
    private final UserBlockRepository userBlockRepository;

    public FriendManagementQueryService(
            UserRepository userRepository,
            UserProfileRepository userProfileRepository,
            FriendshipRepository friendshipRepository,
            UserBlockRepository userBlockRepository
    ) {
        this.userRepository = userRepository;
        this.userProfileRepository = userProfileRepository;
        this.friendshipRepository = friendshipRepository;
        this.userBlockRepository = userBlockRepository;
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public Slice<FriendSummary> getOwnFriends(
            UUID actorId,
            Pageable pageable
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        validatePageable(pageable);
        requireCompatibleReadTransaction();

        if (userRepository.findById(actorId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .isEmpty()
                || !userProfileRepository.existsById(actorId)) {
            throw ineligibleActor();
        }

        Slice<UUID> friendIds = friendshipRepository
                .findActiveFriendUserIdsWithProfile(actorId, pageable);
        if (friendIds.isEmpty()) {
            return new SliceImpl<>(List.of(), pageable, friendIds.hasNext());
        }

        Map<UUID, User> users = usersById(friendIds.getContent());
        Map<UUID, UserProfile> profiles = profilesById(
                friendIds.getContent()
        );
        List<FriendSummary> summaries = friendIds.getContent().stream()
                .map(userId -> friendSummary(userId, users, profiles))
                .toList();

        return new SliceImpl<>(summaries, pageable, friendIds.hasNext());
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public Slice<BlockedUserSummary> getOwnBlockedUsers(
            UUID actorId,
            Pageable pageable
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        validatePageable(pageable);
        requireCompatibleReadTransaction();

        if (!userRepository.existsById(actorId)) {
            throw ineligibleActor();
        }

        Slice<UUID> blockedIds = userBlockRepository.findBlockedUserIds(
                actorId,
                pageable
        );
        if (blockedIds.isEmpty()) {
            return new SliceImpl<>(List.of(), pageable, blockedIds.hasNext());
        }

        Map<UUID, User> users = usersById(blockedIds.getContent());
        Map<UUID, UserProfile> profiles = profilesById(
                blockedIds.getContent()
        );
        List<BlockedUserSummary> summaries = blockedIds.getContent().stream()
                .map(userId -> blockedUserSummary(userId, users, profiles))
                .toList();

        return new SliceImpl<>(summaries, pageable, blockedIds.hasNext());
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public Slice<FriendSummary> getFriendList(
            UUID viewerId,
            UUID ownerId,
            Pageable pageable
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(ownerId, "ownerId is required");
        validatePageable(pageable);
        requireCompatibleReadTransaction();

        SocialAccount viewer = socialAccount(viewerId)
                .orElseThrow(FriendManagementQueryService::ineligibleActor);
        Slice<UUID> friendIds;
        if (viewerId.equals(ownerId)) {
            friendIds = friendshipRepository
                    .findActiveFriendUserIdsWithProfile(ownerId, pageable);
        } else {
            SocialAccount owner = socialAccount(ownerId)
                    .orElseThrow(
                            FriendManagementQueryService::inaccessibleList
                    );
            authorizeThirdPartyList(viewer, owner);
            friendIds = friendshipRepository
                    .findVisibleActiveFriendUserIds(
                            ownerId,
                            viewerId,
                            pageable
                    );
        }

        return enrichFriends(friendIds, pageable);
    }

    @Transactional(
            readOnly = true,
            isolation = Isolation.REPEATABLE_READ
    )
    public OptionalLong getFriendCount(UUID viewerId, UUID ownerId) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(ownerId, "ownerId is required");
        requireCompatibleReadTransaction();

        SocialAccount viewer = socialAccount(viewerId)
                .orElseThrow(FriendManagementQueryService::ineligibleActor);
        if (viewerId.equals(ownerId)) {
            return OptionalLong.of(
                    friendshipRepository.countActiveForUser(ownerId)
            );
        }

        Optional<SocialAccount> owner = socialAccount(ownerId);
        if (owner.isEmpty()
                || userBlockRepository.existsEitherDirection(
                        viewerId,
                        ownerId
                )
                || !friendshipRepository.existsActiveByPair(
                        UserPair.of(viewerId, ownerId)
                )) {
            return OptionalLong.empty();
        }

        return OptionalLong.of(
                friendshipRepository.countVisibleActiveFriendUserIds(
                        ownerId,
                        viewerId
                )
        );
    }

    private Map<UUID, User> usersById(List<UUID> userIds) {
        return userRepository.findAllById(userIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
    }

    private Slice<FriendSummary> enrichFriends(
            Slice<UUID> friendIds,
            Pageable pageable
    ) {
        if (friendIds.isEmpty()) {
            return new SliceImpl<>(List.of(), pageable, friendIds.hasNext());
        }

        Map<UUID, User> users = usersById(friendIds.getContent());
        Map<UUID, UserProfile> profiles = profilesById(
                friendIds.getContent()
        );
        List<FriendSummary> summaries = friendIds.getContent().stream()
                .map(userId -> friendSummary(userId, users, profiles))
                .toList();
        return new SliceImpl<>(summaries, pageable, friendIds.hasNext());
    }

    private Optional<SocialAccount> socialAccount(UUID userId) {
        return userRepository.findById(userId)
                .filter(user -> user.getEmailVerifiedAt() != null)
                .flatMap(user -> userProfileRepository.findById(userId)
                        .map(profile -> new SocialAccount(user, profile)));
    }

    private void authorizeThirdPartyList(
            SocialAccount viewer,
            SocialAccount owner
    ) {
        UUID viewerId = viewer.user().getId();
        UUID ownerId = owner.user().getId();
        if (userBlockRepository.existsEitherDirection(viewerId, ownerId)) {
            throw inaccessibleList();
        }

        switch (owner.profile().getFriendListVisibility()) {
            case PRIVATE -> throw inaccessibleList();
            case FRIENDS_ONLY -> {
                if (!friendshipRepository.existsActiveByPair(
                        UserPair.of(viewerId, ownerId)
                )) {
                    throw inaccessibleList();
                }
            }
            case PUBLIC -> {
            }
        }
    }

    private void requireCompatibleReadTransaction() {
        if (!TransactionSynchronizationManager
                .isActualTransactionActive()) {
            return;
        }

        Integer isolation = TransactionSynchronizationManager
                .getCurrentTransactionIsolationLevel();
        if (!TransactionSynchronizationManager
                .isCurrentTransactionReadOnly()
                || !Objects.equals(
                        isolation,
                        TransactionDefinition.ISOLATION_REPEATABLE_READ
                )) {
            throw new IllegalTransactionStateException(
                    "Friend queries require a read-only "
                            + "REPEATABLE_READ transaction"
            );
        }
    }

    private Map<UUID, UserProfile> profilesById(List<UUID> userIds) {
        return userProfileRepository.findAllById(userIds).stream()
                .collect(Collectors.toMap(
                        UserProfile::getUserId,
                        Function.identity()
                ));
    }

    private FriendSummary friendSummary(
            UUID userId,
            Map<UUID, User> users,
            Map<UUID, UserProfile> profiles
    ) {
        User user = requireUser(userId, users);
        UserProfile profile = profiles.get(userId);
        if (profile == null) {
            throw new IllegalStateException(
                    "Selected friend profile is missing: " + userId
            );
        }
        return new FriendSummary(
                userId,
                profile.getUsername(),
                user.getDisplayName(),
                profile.getAvatarObjectKey()
        );
    }

    private BlockedUserSummary blockedUserSummary(
            UUID userId,
            Map<UUID, User> users,
            Map<UUID, UserProfile> profiles
    ) {
        User user = requireUser(userId, users);
        UserProfile profile = profiles.get(userId);
        return new BlockedUserSummary(
                userId,
                profile == null ? null : profile.getUsername(),
                user.getDisplayName(),
                profile == null ? null : profile.getAvatarObjectKey()
        );
    }

    private User requireUser(UUID userId, Map<UUID, User> users) {
        User user = users.get(userId);
        if (user == null) {
            throw new IllegalStateException(
                    "Selected relationship user is missing: " + userId
            );
        }
        return user;
    }

    private void validatePageable(Pageable pageable) {
        Objects.requireNonNull(pageable, "pageable is required");
        if (pageable.isUnpaged()) {
            throw new IllegalArgumentException("pageable must be paged");
        }
        if (pageable.getSort().isSorted()) {
            throw new IllegalArgumentException(
                    "pageable sort is not supported"
            );
        }
        long offset = pageable.getOffset();
        if (offset < 0) {
            throw new IllegalArgumentException(
                    "pageable offset must not be negative"
            );
        }
        if (offset > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "pageable offset exceeds the JPA limit"
            );
        }
        int pageSize = pageable.getPageSize();
        if (pageSize <= 0) {
            throw new IllegalArgumentException(
                    "pageable size must be positive"
            );
        }
        if (pageSize == Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "pageable size exceeds the JPA fetch limit"
            );
        }
    }

    private static FriendManagementException ineligibleActor() {
        return new FriendManagementException(
                FriendManagementFailureReason.ACTOR_NOT_ELIGIBLE
        );
    }

    private static FriendManagementException inaccessibleList() {
        return new FriendManagementException(
                FriendManagementFailureReason.FRIEND_LIST_NOT_ACCESSIBLE
        );
    }

    private record SocialAccount(User user, UserProfile profile) {
    }
}
