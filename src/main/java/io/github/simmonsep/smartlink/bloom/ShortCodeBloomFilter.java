package io.github.simmonsep.smartlink.bloom;

import io.github.simmonsep.smartlink.exception.DependencyUnavailableException;
import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.github.simmonsep.smartlink.repository.UrlRepository;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Bloom filter in front of the short-code lookup.
 *
 * <p>Readiness contract: while the filter is not ready (first start, Redis data loss, ongoing
 * rebuild) every lookup passes through to the database, so existing codes stay resolvable. A code is
 * registered before the mapping is committed; if registration fails the creation request fails with
 * {@code 503} instead of leaving a committed but permanently blocked code. False positives are
 * harmless because the database lookup corrects them.</p>
 */
@Component
public class ShortCodeBloomFilter {

    /**
     * Diagnostic switch for the A08 baseline: {@code app.bloom.enabled=false} makes every lookup pass
     * through, which is the "no bloom filter" configuration. Never disable it in a real deployment.
     */

    private static final Logger log = LoggerFactory.getLogger(ShortCodeBloomFilter.class);
    private static final String FILTER_NAME = "urlshortener:bloom:short-code";
    private static final String REBUILD_LOCK = "urlshortener:bloom:rebuild-lock";
    private static final long WATCHDOG_SECONDS = 10;

    private final RedissonClient redissonClient;
    private final UrlRepository urlRepository;
    private final LinkMetrics metrics;
    private final long expectedInsertions;
    private final double falsePositiveRate;
    private final boolean rebuildOnStartup;
    private final boolean enabled;

    private volatile RBloomFilter<String> filter;
    private volatile boolean ready;

    private final java.util.concurrent.ScheduledExecutorService watchdog =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "bloom-watchdog");
            thread.setDaemon(true);
            return thread;
        });

    public ShortCodeBloomFilter(
        RedissonClient redissonClient,
        UrlRepository urlRepository,
        LinkMetrics metrics,
        @Value("${app.bloom.expected-insertions}") long expectedInsertions,
        @Value("${app.bloom.false-positive-rate}") double falsePositiveRate,
        @Value("${app.bloom.rebuild-on-startup}") boolean rebuildOnStartup,
        @Value("${app.bloom.enabled:true}") boolean enabled
    ) {
        this.redissonClient = redissonClient;
        this.urlRepository = urlRepository;
        this.metrics = metrics;
        this.expectedInsertions = expectedInsertions;
        this.falsePositiveRate = falsePositiveRate;
        this.rebuildOnStartup = rebuildOnStartup;
        this.enabled = enabled;
    }

    public boolean isReady() {
        return ready;
    }

    /**
     * @return {@code false} only when the filter is ready and the code is certainly absent.
     */
    public boolean mightContain(String shortCode) {
        if (!enabled) {
            metrics.bloom("passthrough");
            return true;
        }
        if (!ready) {
            metrics.bloom("passthrough");
            return true;
        }
        try {
            boolean contained = filter().contains(shortCode);
            metrics.bloom(contained ? "maybe_present" : "blocked");
            return contained;
        } catch (RuntimeException ex) {
            log.warn("bloom lookup failed, using database path: {}", ex.getMessage());
            metrics.bloom("passthrough");
            return true;
        }
    }

    /**
     * Registers a code before it is committed. Failures surface to the caller so that creation can be
     * aborted instead of producing a code the filter would later reject.
     */
    public void register(String shortCode) {
        // Always attempt the add, even while a rebuild is in flight: the rebuild snapshots the database
        // and would otherwise miss a code committed after its query, which would make a freshly created
        // link fail to resolve. The filter is initialised here as well, so creation works before the
        // first rebuild has finished.
        try {
            RBloomFilter<String> bloom = filter();
            if (!bloom.isExists()) {
                bloom.tryInit(expectedInsertions, falsePositiveRate);
            }
            bloom.add(shortCode);
        } catch (RuntimeException ex) {
            throw new DependencyUnavailableException("could not register short code in bloom filter", ex);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void rebuildOnStartup() {
        if (!rebuildOnStartup) {
            return;
        }
        Thread thread = new Thread(this::rebuildQuietly, "bloom-rebuild");
        thread.setDaemon(true);
        thread.start();
        watchdog.scheduleWithFixedDelay(this::verifyFilterStillPresent, WATCHDOG_SECONDS,
            WATCHDOG_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Detects a lost filter (Redis flush, eviction, manual delete). Until the rebuild finishes every
     * lookup passes through to the database instead of answering "not found" for existing codes.
     */
    private void verifyFilterStillPresent() {
        if (!ready) {
            // Either still starting up or a previous rebuild failed: retry until it succeeds.
            rebuildQuietly();
            return;
        }
        try {
            if (!filter().isExists()) {
                ready = false;
                log.warn("bloom filter disappeared, falling back to database until rebuild completes");
                rebuildQuietly();
            }
        } catch (RuntimeException ex) {
            ready = false;
            log.warn("bloom filter readiness check failed: {}", ex.getMessage());
        }
    }

    /**
     * Reloads every stored short code, including inactive and already expired ones: those must still
     * answer {@code 404}/{@code 410} instead of being short-circuited by the filter.
     *
     * @return number of codes loaded, or {@code -1} when another instance holds the rebuild lock
     */
    public int rebuild() {
        RLock lock = redissonClient.getLock(REBUILD_LOCK);
        boolean locked = false;
        try {
            locked = lock.tryLock(0, 120, TimeUnit.SECONDS);
            if (!locked) {
                log.info("bloom rebuild skipped: another instance is rebuilding");
                return -1;
            }
            ready = false;
            RBloomFilter<String> bloom = filter();
            if (!bloom.isExists()) {
                bloom.tryInit(expectedInsertions, falsePositiveRate);
            }
            List<String> codes = urlRepository.findAllShortCodes();
            codes.forEach(bloom::add);
            ready = true;
            log.info("bloom rebuild finished, {} codes loaded", codes.size());
            return codes.size();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("bloom rebuild interrupted", ex);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    private void rebuildQuietly() {
        try {
            rebuild();
        } catch (RuntimeException ex) {
            ready = false;
            log.warn("bloom rebuild failed, all lookups stay on the database path: {}", ex.getMessage());
        }
    }

    private RBloomFilter<String> filter() {
        RBloomFilter<String> current = filter;
        if (current == null) {
            synchronized (this) {
                current = filter;
                if (current == null) {
                    current = redissonClient.getBloomFilter(FILTER_NAME, StringCodec.INSTANCE);
                    filter = current;
                }
            }
        }
        return current;
    }
}
