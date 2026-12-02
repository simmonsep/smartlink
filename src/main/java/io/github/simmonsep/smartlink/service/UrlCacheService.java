package io.github.simmonsep.smartlink.service;

import io.github.simmonsep.smartlink.cache.CacheUnavailableException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Cache-aside store for resolved short links.
 *
 * <p>Reads propagate Redis failures as {@link CacheUnavailableException} so that the redirect path can
 * apply its bounded database budget. Writes and evictions stay best effort: a failed cache fill must
 * never fail a redirect, and a stale entry always carries its own absolute expiry.</p>
 */
@Service
public class UrlCacheService {

    private static final String KEY_PREFIX = "urlshortener:url:";
    private static final Duration DEFAULT_TTL = Duration.ofHours(24);

    private final RedisTemplate<String, UrlCacheEntry> redisTemplate;
    private final ObservationRegistry observationRegistry;
    private final Counter cacheHitCounter;
    private final Counter cacheMissCounter;

    public UrlCacheService(
        RedisTemplate<String, UrlCacheEntry> redisTemplate,
        MeterRegistry meterRegistry,
        ObservationRegistry observationRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.observationRegistry = observationRegistry;
        this.cacheHitCounter = Counter.builder("urlshortener.cache.requests")
            .tag("result", "hit")
            .register(meterRegistry);
        this.cacheMissCounter = Counter.builder("urlshortener.cache.requests")
            .tag("result", "miss")
            .register(meterRegistry);
    }

    public Optional<UrlCacheEntry> get(String shortCode) {
        // The span carries only the result, never the short code: spans are exported to a shared backend.
        return Observation.createNotStarted("cache.url.get", observationRegistry)
            .lowCardinalityKeyValue("cache.name", "urlshortener.url")
            .observe(() -> read(shortCode));
    }

    private Optional<UrlCacheEntry> read(String shortCode) {
        UrlCacheEntry entry;
        try {
            entry = redisTemplate.opsForValue().get(key(shortCode));
        } catch (RuntimeException ex) {
            throw new CacheUnavailableException("redis read failed", ex);
        }
        if (entry != null) {
            cacheHitCounter.increment();
        } else {
            cacheMissCounter.increment();
        }
        return Optional.ofNullable(entry);
    }

    public void put(String shortCode, UrlCacheEntry entry) {
        try {
            redisTemplate.opsForValue().set(key(shortCode), entry,
                computeTtl(entry.getExpiresAt(), entry.isActive()));
        } catch (RuntimeException ex) {
            // Best effort: the next request will simply read the database again.
        }
    }

    public void evict(String shortCode) {
        try {
            redisTemplate.delete(key(shortCode));
        } catch (RuntimeException ex) {
            // Best effort: the entry still expires on its own TTL.
        }
    }

    private Duration computeTtl(Instant expiresAt, boolean active) {
        if (!active) {
            // Keep inactive links briefly so a delete is not re-populated by a racing read.
            return Duration.ofSeconds(1);
        }
        if (expiresAt == null) {
            return DEFAULT_TTL;
        }
        Duration untilExpiry = Duration.between(Instant.now(), expiresAt);
        if (untilExpiry.isNegative() || untilExpiry.isZero()) {
            return Duration.ofSeconds(1);
        }
        return untilExpiry.compareTo(DEFAULT_TTL) < 0 ? untilExpiry : DEFAULT_TTL;
    }

    private String key(String shortCode) {
        return KEY_PREFIX + shortCode;
    }
}
