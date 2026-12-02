package io.github.simmonsep.smartlink.service;

import io.github.simmonsep.smartlink.bloom.ShortCodeBloomFilter;
import io.github.simmonsep.smartlink.cache.CacheUnavailableException;
import io.github.simmonsep.smartlink.cache.DbFallbackBudget;
import io.github.simmonsep.smartlink.cache.ShortCodeLockService;
import io.github.simmonsep.smartlink.entity.Url;
import io.github.simmonsep.smartlink.exception.DependencyUnavailableException;
import io.github.simmonsep.smartlink.exception.UrlNotFoundException;
import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.github.simmonsep.smartlink.repository.UrlRepository;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Resolves a short code to its cached entry.
 *
 * <p>Order: shape check, bloom rejection (codes that certainly do not exist skip the database), cache
 * read, then a per-code lock with a second cache check (single flight), then the database and a cache
 * fill. Failure rules:</p>
 * <ul>
 *   <li>cache unavailable → bounded database fallback, {@code 503} once the budget is exhausted;</li>
 *   <li>lock wait timed out → controlled database read without filling the cache;</li>
 *   <li>database failure → {@code 503}, never {@code 404}.</li>
 * </ul>
 */
@Service
public class UrlResolver {

    private static final Logger log = LoggerFactory.getLogger(UrlResolver.class);
    private static final int MAX_CODE_LENGTH = 20;

    private final UrlRepository urlRepository;
    private final UrlCacheService urlCacheService;
    private final ShortCodeBloomFilter bloomFilter;
    private final ShortCodeLockService lockService;
    private final DbFallbackBudget fallbackBudget;
    private final LinkMetrics linkMetrics;
    private final ObservationRegistry observationRegistry;
    private final boolean singleFlightEnabled;

    public UrlResolver(
        UrlRepository urlRepository,
        UrlCacheService urlCacheService,
        ShortCodeBloomFilter bloomFilter,
        ShortCodeLockService lockService,
        DbFallbackBudget fallbackBudget,
        LinkMetrics linkMetrics,
        ObservationRegistry observationRegistry,
        @Value("${app.cache.single-flight-enabled:true}") boolean singleFlightEnabled
    ) {
        this.urlRepository = urlRepository;
        this.urlCacheService = urlCacheService;
        this.bloomFilter = bloomFilter;
        this.lockService = lockService;
        this.fallbackBudget = fallbackBudget;
        this.linkMetrics = linkMetrics;
        this.observationRegistry = observationRegistry;
        this.singleFlightEnabled = singleFlightEnabled;
    }

    public UrlCacheEntry resolve(String shortCode) {
        if (!isWellFormed(shortCode)) {
            throw new UrlNotFoundException("Short URL not found: " + shortCode);
        }
        if (!bloomFilter.mightContain(shortCode)) {
            throw new UrlNotFoundException("Short URL not found: " + shortCode);
        }

        Optional<UrlCacheEntry> cached;
        try {
            cached = urlCacheService.get(shortCode);
        } catch (CacheUnavailableException ex) {
            return resolveWithBudget(shortCode);
        }
        if (cached.isPresent()) {
            return cached.get();
        }
        return resolveUnderLock(shortCode);
    }

    private UrlCacheEntry resolveUnderLock(String shortCode) {
        if (!singleFlightEnabled) {
            // A08 baseline switch: no lock, every cold request reads the database and refills the cache.
            linkMetrics.cacheFallback("single_flight_disabled");
            return loadFromDatabase(shortCode, true);
        }

        RLock lock;
        try {
            lock = lockService.tryAcquire(shortCode);
        } catch (CacheUnavailableException ex) {
            return resolveWithBudget(shortCode);
        }

        if (lock == null) {
            // Lock wait exceeded: serve a controlled database read, but do not fill the cache, so the
            // holder stays the only writer for this code.
            linkMetrics.cacheFallback("lock_timeout_db");
            return loadFromDatabase(shortCode, false);
        }

        try {
            Optional<UrlCacheEntry> second = Optional.empty();
            try {
                second = urlCacheService.get(shortCode);
            } catch (CacheUnavailableException ex) {
                log.warn("cache read failed inside lock for one code: {}", ex.getMessage());
            }
            if (second.isPresent()) {
                return second.get();
            }
            return loadFromDatabase(shortCode, true);
        } finally {
            lockService.release(lock);
        }
    }

    private UrlCacheEntry resolveWithBudget(String shortCode) {
        if (!fallbackBudget.tryAcquire()) {
            linkMetrics.cacheFallback("db_fallback_exhausted");
            throw new DependencyUnavailableException(
                "cache unavailable and database fallback budget of " + fallbackBudget.budgetPerSecond()
                    + " reads/second exhausted");
        }
        linkMetrics.cacheFallback("db_fallback");
        return loadFromDatabase(shortCode, false);
    }

    private UrlCacheEntry loadFromDatabase(String shortCode, boolean fillCache) {
        Url url;
        try {
            // A dedicated span keeps the database read visible inside the redirect trace without leaking
            // the short code into span attributes.
            url = Observation.createNotStarted("db.url.lookup", observationRegistry)
                .observe(() -> urlRepository.findByShortCode(shortCode)
                    .orElseThrow(() -> new UrlNotFoundException("Short URL not found: " + shortCode)));
            linkMetrics.dbLookup("found");
        } catch (UrlNotFoundException ex) {
            linkMetrics.dbLookup("not_found");
            throw ex;
        } catch (DataAccessException ex) {
            throw new DependencyUnavailableException("database lookup failed", ex);
        }

        UrlCacheEntry entry = UrlCacheEntry.builder()
            .id(url.getId())
            .longUrl(url.getLongUrl())
            .expiresAt(url.getExpiresAt())
            .active(url.isActive())
            .build();

        if (fillCache) {
            urlCacheService.put(shortCode, entry);
        }
        return entry;
    }

    private boolean isWellFormed(String shortCode) {
        return shortCode != null
            && !shortCode.isBlank()
            && shortCode.length() <= MAX_CODE_LENGTH
            && shortCode.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '_' || c == '-');
    }

    /**
     * Rebuild hook used by the maintenance endpoint.
     */
    public int rebuildBloomFilter() {
        return bloomFilter.rebuild();
    }

    /**
     * Exposed for diagnostics/tests: whether the bloom filter currently short-circuits lookups.
     */
    public boolean bloomReady() {
        return bloomFilter.isReady();
    }
}
