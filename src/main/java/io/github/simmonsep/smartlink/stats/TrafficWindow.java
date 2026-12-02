package io.github.simmonsep.smartlink.stats;

import java.time.Instant;
import java.util.List;

/**
 * Statistics for one short code and one UTC window. The same record is returned by the HTTP analytics
 * endpoint, the MCP tool and the AI evidence builder, so all three surfaces report identical numbers.
 */
public record TrafficWindow(
    String shortCode,
    Instant from,
    Instant to,
    String granularity,
    long pv,
    List<Bucket> series,
    String metricDefinition,
    IntegrityHint integrity
) {

    public static final String DEFINITION =
        "PV = number of distinct persisted access events with from <= occurred_at < to (UTC), "
            + "counted after idempotent consumer writes";

    public record Bucket(Instant bucket, long pv) {
    }

    /**
     * Whether the analytics consumer still has unprocessed events. Reported on every response so a
     * caller can tell "no traffic" from "not yet consumed".
     */
    public record IntegrityHint(boolean known, long lag, String note) {

        public static IntegrityHint unknown(String note) {
            return new IntegrityHint(false, -1, note);
        }

        public static IntegrityHint of(long lag) {
            return new IntegrityHint(true, lag, lag > 0
                ? "consumer backlog " + lag + " events; statistics may be incomplete"
                : "consumer backlog empty");
        }
    }
}
