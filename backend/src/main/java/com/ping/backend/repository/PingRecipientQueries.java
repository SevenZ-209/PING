package com.ping.backend.repository;

import com.ping.backend.entity.PingRecipient;

import java.util.Optional;
import java.util.UUID;

public interface PingRecipientQueries {

    Optional<PingRecipient> findRawByPingIdAndRecipientId(
            UUID pingId,
            UUID recipientId
    );

    Optional<UUID> findRawFriendshipIdByPingIdAndRecipientId(
            UUID pingId,
            UUID recipientId
    );

    boolean existsValidInvitation(
            UUID pingId,
            UUID creatorId,
            UUID recipientId
    );
}
