package io.github.simmonsep.smartlink.ai;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.github.simmonsep.smartlink.exception.InvalidRequestException;
import io.github.simmonsep.smartlink.service.AnalyticsService;
import io.github.simmonsep.smartlink.stats.AnomalyDetector;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Guards around the model-facing tools: the toolbox is bound to one short code, one window and one caller,
 * and any argument the model supplies must stay inside that session.
 */
class AnalysisToolboxTest {

    private static final Instant FROM = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-01-02T00:00:00Z");
    private static final Long CALLER = 7L;

    private AnalyticsService analyticsService;
    private AnomalyDetector anomalyDetector;
    private AnalysisToolbox toolbox;

    @BeforeEach
    void setUp() {
        analyticsService = mock(AnalyticsService.class);
        anomalyDetector = mock(AnomalyDetector.class);
        toolbox = new AnalysisToolbox(analyticsService, anomalyDetector,
            org.mockito.Mockito.mock(io.github.simmonsep.smartlink.observability.LinkMetrics.class),
            "ailink", CALLER, FROM, TO);
    }

    @Test
    void omittingArgumentsUsesTheSessionWindow() {
        toolbox.getTrafficStats(null, null, null, null);

        verify(analyticsService).window("ailink", CALLER, FROM, TO,
            io.github.simmonsep.smartlink.stats.Granularity.HOUR);
    }

    @Test
    void repeatingTheSessionArgumentsIsAccepted() {
        toolbox.getTrafficStats("ailink", FROM.toString(), TO.toString(), "DAY");

        verify(analyticsService).window("ailink", CALLER, FROM, TO,
            io.github.simmonsep.smartlink.stats.Granularity.DAY);
    }

    @Test
    void anotherShortCodeIsRejected() {
        assertThatThrownBy(() -> toolbox.getTrafficStats("otherlink", null, null, null))
            .isInstanceOf(InvalidRequestException.class)
            .hasMessageContaining("outside the analysed short code");
        verifyNoInteractions(analyticsService);
    }

    @Test
    void windowOutsideTheSessionIsRejected() {
        assertThatThrownBy(() -> toolbox.getTrafficStats(null, "2025-12-31T00:00:00Z", null, null))
            .isInstanceOf(InvalidRequestException.class)
            .hasMessageContaining("outside the analysed window");
        assertThatThrownBy(() -> toolbox.getTrafficStats(null, null, "2026-01-03T00:00:00Z", null))
            .isInstanceOf(InvalidRequestException.class)
            .hasMessageContaining("outside the analysed window");
        verifyNoInteractions(analyticsService);
    }

    @Test
    void unparsableInstantIsRejected() {
        assertThatThrownBy(() -> toolbox.getTrafficStats(null, "yesterday", null, null))
            .isInstanceOf(InvalidRequestException.class)
            .hasMessageContaining("ISO-8601");
        verifyNoInteractions(analyticsService);
    }

    @Test
    void anomalyToolAppliesTheSameGuards() {
        toolbox.detectTrafficAnomaly("ailink", null, null);
        verify(anomalyDetector).detect("ailink", CALLER, FROM, TO);

        assertThatThrownBy(() -> toolbox.detectTrafficAnomaly("otherlink", null, null))
            .isInstanceOf(InvalidRequestException.class);
        verify(anomalyDetector, org.mockito.Mockito.times(1)).detect(any(), eq(CALLER), any(), any());
    }

    @Test
    void blankShortCodeFallsBackToTheSessionInsteadOfSearchingEverything() {
        toolbox.getTrafficStats("   ", null, null, null);

        verify(analyticsService).window("ailink", CALLER, FROM, TO,
            io.github.simmonsep.smartlink.stats.Granularity.HOUR);
    }
}
