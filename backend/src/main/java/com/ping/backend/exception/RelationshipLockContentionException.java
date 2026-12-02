package com.ping.backend.exception;

public class RelationshipLockContentionException extends RuntimeException {

    public RelationshipLockContentionException(Throwable cause) {
        super("Relationship lock acquisition timed out", cause);
    }
}
