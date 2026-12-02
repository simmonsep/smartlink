package io.github.simmonsep.smartlink.stats;

import io.github.simmonsep.smartlink.entity.Url;
import io.github.simmonsep.smartlink.exception.InvalidRequestException;
import io.github.simmonsep.smartlink.exception.UrlNotFoundException;
import io.github.simmonsep.smartlink.repository.ClickEventRepository;
import io.github.simmonsep.smartlink.repository.UrlRepository;
import io.github.simmonsep.smartlink.service.AnalyticsService;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/**
 * Rule based anomaly detection.
 *
 * <p>The current window is compared with the immediately preceding window of equal length. A verdict
 * requires a baseline of at least {@code app.anomaly.baseline-min-pv} events; the change must reach
 * {@code app.anomaly.change-threshold} (50% by default) to be reported as a spike or a drop. Both values
 * are demo configuration, not tuning claims.</p>
 */
@Service
public class AnomalyDetector {

    private final AnalyticsService analyticsService;
    private final ClickEventRepository clickEventRepository;
    private final UrlRepository urlRepository;
    private final long baselineMinPv;
    private final double changeThreshold;

    public AnomalyDetector(
        AnalyticsService analyticsService,
        ClickEventRepository clickEventRepository,
        UrlRepository urlRepository,
        @Value("${app.anomaly.baseline-min-pv}") long baselineMinPv,
        @Value("${app.anomaly.change-threshold}") double changeThreshold
    ) {
        this.analyticsService = analyticsService;
        this.clickEventRepository = clickEventRepository;
        this.urlRepository = urlRepository;
        this.baselineMinPv = baselineMinPv;
        this.changeThreshold = changeThreshold;
    }

    public AnomalyResult detect(String shortCode, Long requestingUserId, Instant from, Instant to) {
        Url url = requireAccessibleUrl(shortCode, requestingUserId);
        TrafficWindow window = analyticsService.window(shortCode, requestingUserId, from, to, Granularity.HOUR);

        Duration length = Duration.between(window.from(), window.to());
        Instant baselineFrom = window.from().minus(length);

        long currentPv = window.pv();
        long baselinePv = clickEventRepository.countBetween(url.getId(), baselineFrom, window.from());

        AnomalyResult.Window current = new AnomalyResult.Window(window.from(), window.to(), currentPv);
        AnomalyResult.Window baseline = new AnomalyResult.Window(baselineFrom, window.from(), baselinePv);

        TrafficWindow.IntegrityHint backlog = window.integrity();
        String provisional = backlog.known() && backlog.lag() > 0
            ? "conclusion is provisional: " + backlog.note()
            : null;

        if (baselinePv < baselineMinPv) {
            return new AnomalyResult(AnomalyResult.INSUFFICIENT_DATA, AnomalyResult.STABLE, null,
                changeThreshold, baselineMinPv, current, baseline,
                join("baseline window has " + baselinePv + " events, minimum is " + baselineMinPv, provisional));
        }

        double ratio = (currentPv - baselinePv) / (double) baselinePv;
        String direction;
        if (Math.abs(ratio) < changeThreshold) {
            direction = AnomalyResult.STABLE;
        } else {
            direction = ratio > 0 ? AnomalyResult.SPIKE : AnomalyResult.DROP;
        }
        String note = join(String.format("change %.1f%% against threshold %.0f%%",
            ratio * 100, changeThreshold * 100), provisional);
        return new AnomalyResult(AnomalyResult.SUCCESS, direction, ratio, changeThreshold,
            baselineMinPv, current, baseline, note);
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

    private String join(String first, String second) {
        return second == null ? first : first + "; " + second;
    }
}
