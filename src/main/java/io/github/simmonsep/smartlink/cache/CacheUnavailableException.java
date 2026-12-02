package io.github.simmonsep.smartlink.cache;

/**
 * Raised when Redis cannot answer. Callers decide between the bounded database fallback and a
 * {@code 503} response; it must never be converted into "not found".
 */
public class CacheUnavailableException extends RuntimeException {

    public CacheUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
