package io.github.simmonsep.smartlink.cache;

import io.github.simmonsep.smartlink.observability.LinkMetrics;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Per-short-code lock that collapses concurrent cache misses into a single database read.
 *
 * <p>The lock is scoped to one code, waits at most {@code app.cache.lock-wait} and is released
 * automatically after {@code app.cache.lock-lease} in case the holder dies. When the wait times out
 * the caller is told so explicitly and may serve a controlled database read without filling the
 * cache, instead of queueing behind the holder.</p>
 */
@Component
public class ShortCodeLockService {

    private static final String KEY_PREFIX = "urlshortener:lock:url:";

    private final RedissonClient redissonClient;
    private final LinkMetrics metrics;
    private final long waitMillis;
    private final long leaseMillis;

    public ShortCodeLockService(
        RedissonClient redissonClient,
        LinkMetrics metrics,
        @Value("${app.cache.lock-wait}") java.time.Duration lockWait,
        @Value("${app.cache.lock-lease}") java.time.Duration lockLease
    ) {
        this.redissonClient = redissonClient;
        this.metrics = metrics;
        this.waitMillis = lockWait.toMillis();
        this.leaseMillis = lockLease.toMillis();
    }

    /**
     * @return the acquired lock, or {@code null} when another thread holds it
     * @throws CacheUnavailableException when Redis cannot serve the lock request
     */
    public RLock tryAcquire(String shortCode) {
        RLock lock = redissonClient.getLock(KEY_PREFIX + shortCode);
        try {
            boolean acquired = lock.tryLock(waitMillis, leaseMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (acquired) {
                metrics.lock("acquired");
                return lock;
            }
            metrics.lock("timeout");
            return null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            metrics.lock("interrupted");
            return null;
        } catch (RuntimeException ex) {
            metrics.lock("unavailable");
            throw new CacheUnavailableException("redis lock unavailable", ex);
        }
    }

    /**
     * Runs a mutation while holding the per-code lock, so a concurrent cold read cannot read the old row and
     * write it back to the cache after the mutation evicted it.
     *
     * <p>Deletion must cover its <em>commit</em>, not just the row update: the read path fills the cache
     * inside this same lock, therefore no stale fill can survive the eviction that follows the commit.</p>
     *
     * @param waitMillis how long to wait for the lock before giving up
     * @throws io.github.simmonsep.smartlink.exception.DependencyUnavailableException when the lock cannot be
     *         obtained in time or Redis is unavailable; a mutation must not proceed without it
     */
    public void runWithLock(String shortCode, long waitMillis, Runnable action) {
        RLock lock = redissonClient.getLock(KEY_PREFIX + shortCode);
        boolean acquired;
        try {
            acquired = lock.tryLock(waitMillis, leaseMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            metrics.lock("interrupted");
            throw new io.github.simmonsep.smartlink.exception.DependencyUnavailableException(
                "interrupted while waiting for the short code lock");
        } catch (RuntimeException ex) {
            metrics.lock("unavailable");
            throw new io.github.simmonsep.smartlink.exception.DependencyUnavailableException(
                "short code lock unavailable", ex);
        }
        if (!acquired) {
            metrics.lock("timeout");
            throw new io.github.simmonsep.smartlink.exception.DependencyUnavailableException(
                "short code is being modified, retry shortly");
        }
        metrics.lock("acquired");
        try {
            action.run();
        } finally {
            release(lock);
        }
    }

    public void release(RLock lock) {
        if (lock == null) {
            return;
        }
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (RuntimeException ex) {
            // The lease expires on its own; a failed unlock must not fail the redirect.
        }
    }
}
