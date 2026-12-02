package io.github.simmonsep.smartlink.exception;

/**
 * Invalid target URL supplied by the client. Mapped to {@code 400}.
 */
public class InvalidUrlException extends RuntimeException {

    public InvalidUrlException(String message) {
        super(message);
    }
}
