package com.ping.backend.exception;

public class InvalidPaginationException extends RuntimeException {

    public InvalidPaginationException() {
        super("Invalid public pagination parameters");
    }
}
