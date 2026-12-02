package io.github.simmonsep.smartlink.stats;

import java.time.Instant;

/**
 * Deterministic anomaly verdict. The model may speculate about causes, but the verdict, the windows and
 * the numbers here are always produced by the server.
 */
public record AnomalyResult(
    String status,
    String direction,
    Double changeRatio,
    double threshold,
    long baselineMinPv,
    Window current,
    Window baseline,
    String note
) {

    public static final String SUCCESS = "SUCCESS";
    public static final String INSUFFICIENT_DATA = "INSUFFICIENT_DATA";

    public static final String SPIKE = "SPIKE";
    public static final String DROP = "DROP";
    public static final String STABLE = "STABLE";

    public record Window(Instant from, Instant to, long pv) {
    }
}
