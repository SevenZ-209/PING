package com.ping.backend.service;

import com.ping.backend.exception.FriendRequestException;
import com.ping.backend.exception.FriendRequestFailureReason;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

@Service
public class FriendRequestService {

    private static final String PENDING_PAIR_CONSTRAINT =
            "uq_friend_requests_pending_pair";

    private static final String ACTIVE_FRIENDSHIP_CONSTRAINT =
            "uq_friendships_active_pair";

    private static final String UNIQUE_VIOLATION_SQL_STATE = "23505";

    private final FriendRequestTransactionService transactionService;

    public FriendRequestService(
            FriendRequestTransactionService transactionService
    ) {
        this.transactionService = transactionService;
    }

    @Transactional(propagation = Propagation.NEVER)
    public UUID send(UUID actorId, UUID recipientId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(recipientId, "recipientId is required");

        if (actorId.equals(recipientId)) {
            throw new FriendRequestException(
                    FriendRequestFailureReason.SELF_REQUEST
            );
        }

        try {
            return transactionService.send(actorId, recipientId);
        } catch (DataIntegrityViolationException exception) {
            if (isConstraintConflict(
                    exception,
                    PENDING_PAIR_CONSTRAINT
            )) {
                throw new FriendRequestException(
                        FriendRequestFailureReason.PENDING_REQUEST_EXISTS,
                        exception
                );
            }

            throw exception;
        }
    }

    @Transactional(propagation = Propagation.NEVER)
    public UUID accept(UUID actorId, UUID requestId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(requestId, "requestId is required");

        try {
            return transactionService.accept(actorId, requestId);
        } catch (DataIntegrityViolationException exception) {
            if (isConstraintConflict(
                    exception,
                    ACTIVE_FRIENDSHIP_CONSTRAINT
            )) {
                throw new FriendRequestException(
                        FriendRequestFailureReason.ALREADY_FRIENDS,
                        exception
                );
            }

            throw exception;
        }
    }

    @Transactional(propagation = Propagation.NEVER)
    public void decline(UUID actorId, UUID requestId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(requestId, "requestId is required");

        transactionService.decline(actorId, requestId);
    }

    @Transactional(propagation = Propagation.NEVER)
    public void cancel(UUID actorId, UUID requestId) {
        Objects.requireNonNull(actorId, "actorId is required");
        Objects.requireNonNull(requestId, "requestId is required");

        transactionService.cancel(actorId, requestId);
    }

    private boolean isConstraintConflict(
            Throwable failure,
            String constraintName
    ) {
        Throwable current = failure;

        while (current != null) {
            if (current instanceof ConstraintViolationException violation) {
                SQLException sqlException = violation.getSQLException();

                return constraintName.equals(
                        violation.getConstraintName()
                ) && sqlException != null
                        && UNIQUE_VIOLATION_SQL_STATE.equals(
                                sqlException.getSQLState()
                        );
            }

            current = current.getCause();
        }

        return false;
    }
}
