package io.github.simmonsep.smartlink.event;

import java.time.Instant;
import java.util.UUID;

/**
 * One access event.
 *
 * <p>{@code eventId} is the idempotency key for the whole pipeline: producer retries and consumer
 * redeliveries reuse it, and the database enforces uniqueness on it. The remaining fields are what the
 * upstream analytics response still needs (daily counts and top referrers).</p>
 */
public record AccessEvent(
    UUID eventId,
    Long urlId,
    Instant occurredAt,
    String referrer,
    String userAgent,
    String ipHash
) {

    private static final int MAX_HEADER_LENGTH = 512;

    public static AccessEvent of(Long urlId, Instant occurredAt, String referrer, String userAgent, String ipHash) {
        return new AccessEvent(UUID.randomUUID(), urlId, occurredAt,
            truncate(referrer), truncate(userAgent), truncate(ipHash));
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= MAX_HEADER_LENGTH ? value : value.substring(0, MAX_HEADER_LENGTH);
    }
}
