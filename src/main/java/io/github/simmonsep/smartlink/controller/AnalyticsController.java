package io.github.simmonsep.smartlink.controller;

import io.github.simmonsep.smartlink.dto.response.AnalyticsResponse;
import io.github.simmonsep.smartlink.service.AnalyticsService;
import java.time.Instant;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/urls")
public class AnalyticsController {

    private final AnalyticsService analyticsService;

    public AnalyticsController(AnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    /**
     * Upstream response fields are unchanged. Passing {@code from}/{@code to}/{@code granularity} adds the
     * windowed view (zero-filled UTC buckets, metric definition, backlog hint); without parameters the
     * window defaults to the last 24 hours.
     */
    @GetMapping("/{shortCode}/analytics")
    public ResponseEntity<AnalyticsResponse> getAnalytics(
        @PathVariable String shortCode,
        @RequestParam(required = false) Instant from,
        @RequestParam(required = false) Instant to,
        @RequestParam(required = false) String granularity,
        Authentication authentication
    ) {
        return ResponseEntity.ok(
            analyticsService.getAnalytics(shortCode, resolveUserId(authentication), from, to, granularity));
    }

    private Long resolveUserId(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
