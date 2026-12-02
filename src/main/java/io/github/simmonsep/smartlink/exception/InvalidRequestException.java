package io.github.simmonsep.smartlink.exception;

/**
 * Malformed query parameters (window, granularity, pagination). Mapped to {@code 400}.
 */
public class InvalidRequestException extends RuntimeException {

    public InvalidRequestException(String message) {
        super(message);
    }
}
