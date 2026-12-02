package io.github.simmonsep.smartlink.dto.response;

import io.github.simmonsep.smartlink.stats.TrafficWindow;
import java.time.LocalDate;
import java.util.List;

/**
 * Analytics response.
 *
 * <p>The first four components are the upstream contract and stay unchanged; the trailing components add
 * the windowed view (explicit {@code from}/{@code to}/{@code granularity}, zero-filled UTC buckets) plus
 * the integrity hint, so a caller can compare a window PV against the all-time counter.</p>
 */
public record AnalyticsResponse(
    String shortCode,
    long totalClicks,
    List<DailyCount> clicksLast7Days,
    List<ReferrerCount> topReferrers,
    TrafficWindow window,
    String metricDefinition,
    Integrity integrity
) {

    public record DailyCount(LocalDate date, long count) {
    }

    public record ReferrerCount(String referrer, long count) {
    }

    public record Integrity(boolean known, long lag, String note) {
    }
}
