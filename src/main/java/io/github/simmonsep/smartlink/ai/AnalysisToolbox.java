package io.github.simmonsep.smartlink.ai;

import io.github.simmonsep.smartlink.exception.InvalidRequestException;
import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.github.simmonsep.smartlink.service.AnalyticsService;
import io.github.simmonsep.smartlink.stats.AnomalyDetector;
import io.github.simmonsep.smartlink.stats.AnomalyResult;
import io.github.simmonsep.smartlink.stats.Granularity;
import io.github.simmonsep.smartlink.stats.TrafficWindow;
import java.time.Instant;
import java.util.Objects;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Read-only tools exposed to the model for one analysis request.
 *
 * <p>The toolbox is bound to the short code, window and caller of the incoming request. Any argument the
 * model supplies is checked against that session, so a prompt injection inside the question cannot widen
 * the query scope or reach another user's links.</p>
 */
public class AnalysisToolbox {

    private final AnalyticsService analyticsService;
    private final LinkMetrics metrics;
    private final AnomalyDetector anomalyDetector;
    private final String shortCode;
    private final Long callerId;
    private final Instant from;
    private final Instant to;

    public AnalysisToolbox(AnalyticsService analyticsService, AnomalyDetector anomalyDetector,
        LinkMetrics metrics,
                          String shortCode, Long callerId, Instant from, Instant to) {
        this.analyticsService = analyticsService;
        this.anomalyDetector = anomalyDetector;
        this.metrics = metrics;
        this.shortCode = shortCode;
        this.callerId = callerId;
        this.from = from;
        this.to = to;
    }

    @Tool(name = "get_traffic_stats",
        description = "Return total PV and the zero-filled UTC series of the analysed window.")
    public TrafficWindow getTrafficStats(
        @ToolParam(description = "short code; must equal the analysed one", required = false) String shortCode,
        @ToolParam(description = "ISO-8601 start instant, inclusive", required = false) String from,
        @ToolParam(description = "ISO-8601 end instant, exclusive", required = false) String to,
        @ToolParam(description = "HOUR or DAY", required = false) String granularity
    ) {
        metrics.aiToolCall("get_traffic_stats");
        checkCode(shortCode);
        return analyticsService.window(this.shortCode, callerId,
            checkRange(from, this.from), checkRange(to, this.to), Granularity.parse(granularity));
    }

    @Tool(name = "detect_traffic_anomaly",
        description = "Compare the analysed window with the immediately preceding equal window.")
    public AnomalyResult detectTrafficAnomaly(
        @ToolParam(description = "short code; must equal the analysed one", required = false) String shortCode,
        @ToolParam(description = "ISO-8601 start instant", required = false) String from,
        @ToolParam(description = "ISO-8601 end instant", required = false) String to
    ) {
        metrics.aiToolCall("detect_traffic_anomaly");
        checkCode(shortCode);
        return anomalyDetector.detect(this.shortCode, callerId,
            checkRange(from, this.from), checkRange(to, this.to));
    }

    private void checkCode(String candidate) {
        if (candidate != null && !candidate.isBlank() && !Objects.equals(candidate.trim(), shortCode)) {
            throw new InvalidRequestException("tool argument outside the analysed short code");
        }
    }

    private Instant checkRange(String candidate, Instant fallback) {
        if (candidate == null || candidate.isBlank()) {
            return fallback;
        }
        Instant parsed;
        try {
            parsed = Instant.parse(candidate.trim());
        } catch (RuntimeException ex) {
            throw new InvalidRequestException("tool argument is not an ISO-8601 instant");
        }
        if (parsed.isBefore(from) || parsed.isAfter(to)) {
            throw new InvalidRequestException("tool argument outside the analysed window");
        }
        return parsed;
    }
}
