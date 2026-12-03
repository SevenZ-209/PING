package com.ping.backend.service;

import com.ping.backend.entity.FriendListVisibility;
import com.ping.backend.exception.FriendManagementException;
import com.ping.backend.exception.FriendManagementFailureReason;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.UUID;

@Service
public class FriendManagementService {

    private final FriendManagementTransactionService transactionService;

    public FriendManagementService(
            FriendManagementTransactionService transactionService
    ) {
        this.transactionService = transactionService;
    }

    @Transactional(propagation = Propagation.NEVER)
    public void unfriend(UUID actorId, UUID otherUserId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(otherUserId, "otherUserId is required");

        if (actorId.equals(otherUserId)) {
            throw new FriendManagementException(
                    FriendManagementFailureReason.SELF_TARGET
            );
        }

        transactionService.unfriend(actorId, otherUserId);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void block(UUID actorId, UUID targetId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(targetId, "targetId is required");

        if (actorId.equals(targetId)) {
            throw new FriendManagementException(
                    FriendManagementFailureReason.SELF_TARGET
            );
        }

        transactionService.block(actorId, targetId);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void unblock(UUID actorId, UUID targetId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(targetId, "targetId is required");

        if (actorId.equals(targetId)) {
            throw new FriendManagementException(
                    FriendManagementFailureReason.SELF_TARGET
            );
        }

        transactionService.unblock(actorId, targetId);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void updateFriendListVisibility(
            UUID actorId,
            FriendListVisibility visibility
    ) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(visibility, "visibility is required");
        transactionService.updateFriendListVisibility(actorId, visibility);
    }
}
