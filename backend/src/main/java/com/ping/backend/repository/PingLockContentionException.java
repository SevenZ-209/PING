package com.ping.backend.repository;

public class PingLockContentionException extends RuntimeException {

    public PingLockContentionException(Throwable cause) {
        super("Ping lock acquisition timed out", cause);
    }
}
