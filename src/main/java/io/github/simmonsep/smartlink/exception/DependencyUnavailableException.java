package io.github.simmonsep.smartlink.exception;

/**
 * A dependency the request cannot proceed without is unavailable. Mapped to {@code 503} so that a
 * cache or database outage is never reported as {@code 404}.
 */
public class DependencyUnavailableException extends RuntimeException {

    public DependencyUnavailableException(String message) {
        super(message);
    }

    public DependencyUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
