package io.github.simmonsep.smartlink.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Metrics added by SmartLink. Tag values are restricted to small fixed sets (result / reason), so
 * cardinality stays bounded. Short codes, URLs and tokens never become tags.
 */
@Component
public class LinkMetrics {

    private final MeterRegistry registry;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final AtomicLong lagGauge = new AtomicLong();

    public LinkMetrics(MeterRegistry registry) {
        this.registry = registry;
        // Registered eagerly: a gauge that only appears after the first call is useless on an idle service.
        Gauge.builder("urlshortener.events.lag", lagGauge, AtomicLong::get)
            .description("Consumer lag of the click event group, -1 when the broker cannot be read")
            .register(registry);
    }

    private Counter counter(String name, String tagKey, String tagValue) {
        return counters.computeIfAbsent(name + '|' + tagKey + '|' + tagValue,
            ignored -> Counter.builder(name).tag(tagKey, tagValue).register(registry));
    }

    /**
     * Actual database lookups per result. This is the counter used to verify the cache/bloom benefits:
     * it is incremented where the repository call happens, so it tracks real SQL executions, not guesses.
     */
    public void dbLookup(String result) {
        counter("urlshortener.db.lookups", "result", result).increment();
    }

    /** Counts the read-only tools the model may call during an analysis. */
    public void aiToolCall(String tool) {
        counter("urlshortener.ai.tool_calls", "tool", tool).increment();
    }

    public void bloom(String result) {
        counter("urlshortener.bloom.lookups", "result", result).increment();
    }

    public void lock(String result) {
        counter("urlshortener.cache.lock", "result", result).increment();
    }

    public void cacheFallback(String reason) {
        counter("urlshortener.cache.requests", "result", reason).increment();
    }

    public void createRateLimit(String result) {
        counter("urlshortener.ratelimit.create", "result", result).increment();
    }

    public void keyAllocation(String result) {
        counter("urlshortener.shortcode.allocation", "result", result).increment();
    }

    public void eventProduced(String result, int count) {
        counter("urlshortener.events.produced", "result", result).increment(count);
    }

    public void eventsConsumed(String result, int count) {
        counter("urlshortener.events.consumed", "result", result).increment(count);
    }

    /**
     * Consumer lag is a level, not an event, so it is published as a gauge; the counter next to it counts
     * how often the probe could (not) read the broker.
     */
    public void consumerLag(long lag, boolean known) {
        lagGauge.set(lag);
        counter("urlshortener.events.lag_samples", "known", Boolean.toString(known)).increment();
    }
}
