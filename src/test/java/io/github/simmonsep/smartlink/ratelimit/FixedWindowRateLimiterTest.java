package io.github.simmonsep.smartlink.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.simmonsep.smartlink.exception.DependencyUnavailableException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Regression guard for the fixed-window limiter that the cloud capacity run selected for the redirect
 * tier (see {@code docs/capacity-cloud.md}).
 *
 * <p>Three properties matter and each has its own test: the counter is atomic under concurrency, the
 * window really expires, and two application instances sharing one Redis enforce one shared quota. Only
 * Redis is started here - the limiter has no other dependency.</p>
 *
 * <p><strong>Every test first aligns to a window boundary.</strong> The limiter keys the counter by the
 * window start, so a sequence of quick calls that straddles a boundary lands in two different keys and
 * sees two independent quotas - which made the first version of these tests pass or fail depending on
 * where in the window the run happened to start.</p>
 */
@Testcontainers
class FixedWindowRateLimiterTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;
    private FixedWindowRateLimiter limiter;

    @BeforeEach
    void setUp() {
        connectionFactory = new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
        connectionFactory.afterPropertiesSet();
        limiter = new FixedWindowRateLimiter(new StringRedisTemplate(connectionFactory));
        try (var connection = connectionFactory.getConnection()) {
            connection.serverCommands().flushDb();
        }
    }

    /** Sleeps until just after a window boundary so the following calls share one window. */
    private static void alignToWindowStart(long windowMillis) throws InterruptedException {
        long offset = System.currentTimeMillis() % windowMillis;
        Thread.sleep(windowMillis - offset + 30);
    }

    @Test
    void theQuotaIsAtomicUnderConcurrency() throws Exception {
        int limit = 5;
        int concurrent = 40;
        long window = 30_000;
        alignToWindowStart(window);

        ExecutorService executor = Executors.newFixedThreadPool(concurrent);
        CountDownLatch startLine = new CountDownLatch(1);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try {
            List<Callable<Void>> calls = IntStream.range(0, concurrent)
                .<Callable<Void>>mapToObj(index -> () -> {
                    startLine.await(5, TimeUnit.SECONDS);
                    FixedWindowRateLimiter.Decision decision = limiter.acquire("test:concurrent", limit, window);
                    if (decision.allowed()) {
                        allowed.incrementAndGet();
                    } else {
                        rejected.incrementAndGet();
                    }
                    return null;
                })
                .toList();

            List<Future<Void>> futures = calls.stream().map(executor::submit).toList();
            startLine.countDown();
            for (Future<Void> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(allowed.get())
            .as("the Lua counter must grant exactly the quota, never more")
            .isEqualTo(limit);
        assertThat(rejected.get()).isEqualTo(concurrent - limit);
    }

    @Test
    void theWindowExpiresAndRestoresTheQuota() throws Exception {
        long window = 2_000;
        alignToWindowStart(window);

        assertThat(limiter.acquire("test:expiry", 2, window).allowed()).isTrue();
        assertThat(limiter.acquire("test:expiry", 2, window).allowed()).isTrue();

        FixedWindowRateLimiter.Decision third = limiter.acquire("test:expiry", 2, window);
        assertThat(third.allowed()).isFalse();
        assertThat(third.retryAfterSeconds()).isPositive();

        // One whole window later the counter starts again: the key embeds the window start, so no reset.
        alignToWindowStart(window);
        FixedWindowRateLimiter.Decision afterExpiry = limiter.acquire("test:expiry", 2, window);
        assertThat(afterExpiry.allowed())
            .as("a new window must grant the quota again")
            .isTrue();
        assertThat(afterExpiry.count()).isEqualTo(1);
    }

    @Test
    void twoInstancesSharingRedisEnforceOneQuota() throws Exception {
        long window = 30_000;
        alignToWindowStart(window);

        // Two limiters over the same Redis stand for two application instances behind the same quota.
        FixedWindowRateLimiter instanceA = new FixedWindowRateLimiter(new StringRedisTemplate(connectionFactory));
        FixedWindowRateLimiter instanceB = new FixedWindowRateLimiter(new StringRedisTemplate(connectionFactory));

        assertThat(instanceA.acquire("test:shared", 3, window).allowed()).isTrue();
        assertThat(instanceA.acquire("test:shared", 3, window).allowed()).isTrue();
        assertThat(instanceB.acquire("test:shared", 3, window).allowed())
            .as("the second instance must see the counter of the first one")
            .isTrue();

        FixedWindowRateLimiter.Decision fourth = instanceB.acquire("test:shared", 3, window);
        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.count()).isEqualTo(4);
        assertThat(instanceA.acquire("test:shared", 3, window).allowed()).isFalse();
    }

    @Test
    void differentSubjectsDoNotShareAQuota() throws Exception {
        long window = 30_000;
        alignToWindowStart(window);

        assertThat(limiter.acquire("test:subject-a", 1, window).allowed()).isTrue();
        assertThat(limiter.acquire("test:subject-a", 1, window).allowed()).isFalse();
        assertThat(limiter.acquire("test:subject-b", 1, window).allowed())
            .as("another subject must get its own window")
            .isTrue();
    }

    @Test
    void anUnavailableStoreFailsLoudlyInsteadOfGranting() {
        connectionFactory.destroy();
        assertThatThrownBy(() -> limiter.acquire("test:down", 10, 60_000))
            .as("a limiter that cannot count must not let traffic through silently")
            .isInstanceOf(DependencyUnavailableException.class);
    }
}
