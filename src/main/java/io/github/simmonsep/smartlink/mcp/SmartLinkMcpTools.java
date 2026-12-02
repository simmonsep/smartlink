package io.github.simmonsep.smartlink.mcp;

import io.github.simmonsep.smartlink.dto.response.UrlDetailsResponse;
import io.github.simmonsep.smartlink.service.AnalyticsService;
import io.github.simmonsep.smartlink.service.UrlService;
import io.github.simmonsep.smartlink.stats.AnomalyDetector;
import io.github.simmonsep.smartlink.stats.AnomalyResult;
import io.github.simmonsep.smartlink.stats.Granularity;
import io.github.simmonsep.smartlink.stats.TrafficWindow;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Read-only MCP surface: exactly three tools, no write path.
 *
 * <p>Authorisation reuses the same JWT and ownership rules as the HTTP API. The MCP endpoint is a
 * {@code POST /mcp} handler, so the security context of the calling request is still bound to the thread
 * while the tool executes; the caller id is therefore read from {@link SecurityContextHolder} and passed
 * down to the statistics service, which applies the same ownership check as the REST controller.</p>
 */
@Component
public class SmartLinkMcpTools {

    private static final Logger log = LoggerFactory.getLogger(SmartLinkMcpTools.class);

    private final AnalyticsService analyticsService;
    private final AnomalyDetector anomalyDetector;
    private final UrlService urlService;

    public SmartLinkMcpTools(AnalyticsService analyticsService, AnomalyDetector anomalyDetector,
                             UrlService urlService) {
        this.analyticsService = analyticsService;
        this.anomalyDetector = anomalyDetector;
        this.urlService = urlService;
    }

    @Tool(name = "get_short_link",
        description = "Get the lifecycle of a short link: short code, creation time, expiry time and status.")
    public Map<String, Object> getShortLink(
        @ToolParam(description = "base62 short code, 1-20 characters") String shortCode
    ) {
        UrlDetailsResponse details = urlService.getDetails(shortCode, callerId());
        return Map.of(
            "shortCode", details.shortCode(),
            "createdAt", String.valueOf(details.createdAt()),
            "expiresAt", details.expiresAt() == null ? "none" : details.expiresAt().toString(),
            "status", details.active() ? "ACTIVE" : "INACTIVE",
            "totalClicks", details.clickCount()
        );
    }

    @Tool(name = "get_traffic_stats",
        description = "Get total PV and a zero-filled UTC time series for a short link inside a window.")
    public TrafficWindow getTrafficStats(
        @ToolParam(description = "base62 short code, 1-20 characters") String shortCode,
        @ToolParam(description = "ISO-8601 instant, inclusive; omit for the default window", required = false)
        String from,
        @ToolParam(description = "ISO-8601 instant, exclusive; omit for now", required = false) String to,
        @ToolParam(description = "HOUR or DAY", required = false) String granularity
    ) {
        return analyticsService.window(shortCode, callerId(), parseInstant(from), parseInstant(to),
            Granularity.parse(granularity));
    }

    @Tool(name = "detect_traffic_anomaly",
        description = "Compare a window with the immediately preceding equal window and return the rule verdict.")
    public AnomalyResult detectTrafficAnomaly(
        @ToolParam(description = "base62 short code, 1-20 characters") String shortCode,
        @ToolParam(description = "ISO-8601 instant, inclusive", required = false) String from,
        @ToolParam(description = "ISO-8601 instant, exclusive", required = false) String to
    ) {
        return anomalyDetector.detect(shortCode, callerId(), parseInstant(from), parseInstant(to));
    }

    private Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(value.trim());
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("timestamp must be ISO-8601, e.g. 2026-01-31T00:00:00Z");
        }
    }

    private Long callerId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof Long userId) {
            return userId;
        }
        log.debug("no authenticated caller bound to the MCP tool invocation");
        return null;
    }
}
