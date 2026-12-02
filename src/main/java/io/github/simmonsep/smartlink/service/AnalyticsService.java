package io.github.simmonsep.smartlink.service;

import io.github.simmonsep.smartlink.dto.response.AnalyticsResponse;
import io.github.simmonsep.smartlink.entity.Url;
import io.github.simmonsep.smartlink.exception.InvalidRequestException;
import io.github.simmonsep.smartlink.exception.UrlNotFoundException;
import io.github.simmonsep.smartlink.repository.ClickEventRepository;
import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.github.simmonsep.smartlink.repository.UrlRepository;
import io.github.simmonsep.smartlink.stats.BacklogProbe;
import io.github.simmonsep.smartlink.stats.Granularity;
import io.github.simmonsep.smartlink.stats.TrafficWindow;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The single statistics implementation. HTTP, MCP and the ChatClient tool adapter all read through this
 * class, which is what keeps the three surfaces consistent.
 *
 * <p>Metric definition: PV counts persisted, de-duplicated access events whose {@code clicked_at} falls
 * in {@code [from, to)} in UTC. Buckets are zero filled so the series always covers the requested window,
 * and the sum of the buckets always equals the reported PV.</p>
 */
@Service
public class AnalyticsService {

    private final UrlRepository urlRepository;
    private final ClickEventRepository clickEventRepository;
    private final BacklogProbe backlogProbe;
    private final LinkMetrics linkMetrics;
    private final ObservationRegistry observationRegistry;
    private final int maxRangeDays;
    private final int defaultWindowHours;

    public AnalyticsService(
        UrlRepository urlRepository,
        ClickEventRepository clickEventRepository,
        BacklogProbe backlogProbe,
        LinkMetrics linkMetrics,
        ObservationRegistry observationRegistry,
        @Value("${app.stats.max-range-days}") int maxRangeDays,
        @Value("${app.stats.default-window-hours}") int defaultWindowHours
    ) {
        this.urlRepository = urlRepository;
        this.clickEventRepository = clickEventRepository;
        this.backlogProbe = backlogProbe;
        this.linkMetrics = linkMetrics;
        this.observationRegistry = observationRegistry;
        this.maxRangeDays = maxRangeDays;
        this.defaultWindowHours = defaultWindowHours;
    }

    @Transactional(readOnly = true)
    public AnalyticsResponse getAnalytics(String shortCode, Long requestingUserId) {
        return getAnalytics(shortCode, requestingUserId, null, null, null);
    }

    @Transactional(readOnly = true)
    public AnalyticsResponse getAnalytics(
        String shortCode,
        Long requestingUserId,
        Instant from,
        Instant to,
        String granularity
    ) {
        Url url = requireAccessibleUrl(shortCode, requestingUserId);

        long totalClicks = clickEventRepository.countByUrlId(url.getId());

        Instant since = Instant.now().minus(7, ChronoUnit.DAYS);
        var dailyCounts = clickEventRepository.countByDaySince(url.getId(), since).stream()
            .map(row -> new AnalyticsResponse.DailyCount(row.getDay(), row.getCount()))
            .toList();

        var topReferrers = clickEventRepository.topReferrers(url.getId()).stream()
            .map(row -> new AnalyticsResponse.ReferrerCount(row.getReferrer(), row.getCount()))
            .toList();

        TrafficWindow window = windowFor(url, from, to, Granularity.parse(granularity));
        TrafficWindow.IntegrityHint hint = window.integrity();

        return new AnalyticsResponse(
            shortCode,
            totalClicks,
            dailyCounts,
            topReferrers,
            window,
            TrafficWindow.DEFINITION,
            new AnalyticsResponse.Integrity(hint.known(), hint.lag(), hint.note())
        );
    }

    /**
     * Windowed statistics for one short code. Used by the MCP tools and the AI evidence builder.
     */
    @Transactional(readOnly = true)
    public TrafficWindow window(String shortCode, Long requestingUserId, Instant from, Instant to,
                                Granularity granularity) {
        Url url = requireAccessibleUrl(shortCode, requestingUserId);
        // One span per statistics query: this is the unit MCP tools and the AI tool loop both call.
        return Observation.createNotStarted("stats.window", observationRegistry)
            .lowCardinalityKeyValue("granularity", granularity.name())
            .observe(() -> windowFor(url, from, to, granularity));
    }

    public TrafficWindow.IntegrityHint backlog() {
        TrafficWindow.IntegrityHint hint = backlogProbe.current();
        linkMetrics.consumerLag(hint.known() ? hint.lag() : -1, hint.known());
        return hint;
    }

    private TrafficWindow windowFor(Url url, Instant from, Instant to, Granularity granularity) {
        Window window = validateWindow(from, to);

        Map<Instant, Long> buckets = new HashMap<>();
        clickEventRepository.countBuckets(url.getId(), granularity.sqlUnit(), window.from(), window.to())
            .forEach(row -> buckets.put(row.getBucket().toInstant(ZoneOffset.UTC), row.getCount()));

        List<TrafficWindow.Bucket> series = new ArrayList<>();
        Instant cursor = granularity.alignStart(window.from());
        while (cursor.isBefore(window.to())) {
            series.add(new TrafficWindow.Bucket(cursor, buckets.getOrDefault(cursor, 0L)));
            cursor = cursor.plus(granularity.step());
        }
        long pv = series.stream().mapToLong(TrafficWindow.Bucket::pv).sum();

        return new TrafficWindow(url.getShortCode(), window.from(), window.to(), granularity.name(),
            pv, series, TrafficWindow.DEFINITION, backlogProbe.current());
    }

    private Window validateWindow(Instant from, Instant to) {
        Instant resolvedTo = to == null ? Instant.now() : to;
        Instant resolvedFrom = from == null
            ? resolvedTo.minus(Duration.ofHours(defaultWindowHours))
            : from;
        if (!resolvedFrom.isBefore(resolvedTo)) {
            throw new InvalidRequestException("from must be earlier than to");
        }
        if (Duration.between(resolvedFrom, resolvedTo).compareTo(Duration.ofDays(maxRangeDays)) > 0) {
            throw new InvalidRequestException("window is limited to " + maxRangeDays + " days");
        }
        return new Window(resolvedFrom, resolvedTo);
    }

    private Url requireAccessibleUrl(String shortCode, Long requestingUserId) {
        Url url = urlRepository.findByShortCode(shortCode)
            .filter(Url::isActive)
            .orElseThrow(() -> new UrlNotFoundException("Short URL not found: " + shortCode));

        if (url.getUserId() != null && !url.getUserId().equals(requestingUserId)) {
            throw new AccessDeniedException("You do not have access to this short URL's analytics");
        }
        return url;
    }

    private record Window(Instant from, Instant to) {
    }
}
