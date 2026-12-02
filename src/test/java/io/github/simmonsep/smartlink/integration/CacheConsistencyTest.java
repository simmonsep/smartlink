package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.simmonsep.smartlink.bloom.ShortCodeBloomFilter;
import io.github.simmonsep.smartlink.cache.ShortCodeLockService;
import io.github.simmonsep.smartlink.service.UrlCacheEntry;
import io.github.simmonsep.smartlink.service.UrlCacheService;
import io.github.simmonsep.smartlink.service.UrlService;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Acceptance A03 on real Redis and PostgreSQL.
 *
 * <p>Database reads are measured with Hibernate's entity load counter: a cached redirect performs no
 * entity load, a cold one performs exactly one, and a bloom rejection performs none at all. Every
 * request carries its own {@code X-Forwarded-For} so that the fixed-window creation quota (5/minute
 * per client address) cannot leak between test methods.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
        // These tests separate clients with X-Forwarded-For, so the test client is declared a trusted proxy.
        "app.trusted-proxies=127.0.0.1/32",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "app.cache.lock-wait=500ms",
        "app.rate-limit.redirect.capacity=10000"
    }
)
@AutoConfigureMockMvc
@Testcontainers
class CacheConsistencyTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private ShortCodeBloomFilter bloomFilter;

    @Autowired
    @Qualifier("urlCacheRedisTemplate")
    private RedisTemplate<String, UrlCacheEntry> cacheRedisTemplate;

    @Autowired
    private UrlService urlService;

    @Autowired
    private UrlCacheService urlCacheService;

    @Autowired
    private ShortCodeLockService lockService;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Statistics statistics;

    @BeforeEach
    void setUp() {
        statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        Awaitility.await().atMost(30, TimeUnit.SECONDS).until(bloomFilter::isReady);
        statistics.clear();
    }

    private void createLink(String alias, String clientIp) throws Exception {
        mockMvc.perform(post("/api/v1/urls")
                .header("X-Forwarded-For", clientIp)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/" + alias + "\",\"customAlias\":\"" + alias + "\"}"))
            .andExpect(status().isCreated());
    }

    /**
     * A03 regression: deleting must cover its commit with the same per-code lock the read path uses to fill
     * the cache. The fence below plays the role of an in-flight cold read: it holds the lock, writes the
     * entry it just read from the database (still active at that moment), and only then releases. If the
     * delete committed or evicted outside the lock, that stale entry would survive and keep answering 302.
     */
    @Test
    void deleteCoversCommitWithLockSoAStaleRefillCannotSurvive() throws Exception {
        String token = register("delete-race@example.com");
        mockMvc.perform(post("/api/v1/urls")
                .header("Authorization", "Bearer " + token)
                .header("X-Forwarded-For", "10.9.9.1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/race\",\"customAlias\":\"racelink\"}"))
            .andExpect(status().isCreated());

        mockMvc.perform(get("/racelink").header("X-Forwarded-For", "10.9.9.1"))
            .andExpect(status().isFound());
        assertThat(cacheRedisTemplate.hasKey("urlshortener:url:racelink")).isTrue();

        Long ownerId = jdbcTemplate.queryForObject(
            "select user_id from urls where short_code = ?", Long.class, "racelink");

        // Fence: stand in for a reader that is inside its critical section.
        var lock = lockService.tryAcquire("racelink");
        assertThat(lock).as("fence lock must be available").isNotNull();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            var deletion = executor.submit(() -> {
                urlService.deleteShortUrl("racelink", ownerId);
                return null;
            });

            // The delete must block on the lock instead of committing behind the reader's back.
            Thread.sleep(400);
            assertThat(deletion.isDone())
                .as("delete must not commit while a reader holds the short-code lock")
                .isFalse();

            // The in-flight reader finishes: it stores the row it read while the link was still active.
            urlCacheService.put("racelink", UrlCacheEntry.builder()
                .id(9_000L).longUrl("https://example.com/race").active(true).build());

            lockService.release(lock);
            deletion.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            lockService.release(lock);
        }

        Boolean active = jdbcTemplate.queryForObject(
            "select is_active from urls where short_code = ?", Boolean.class, "racelink");
        assertThat(active).isFalse();
        assertThat(cacheRedisTemplate.hasKey("urlshortener:url:racelink"))
            .as("the stale entry written by the reader must not survive the delete")
            .isFalse();

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/racelink").header("X-Forwarded-For", "10.9.9.1"))
                .andExpect(status().isNotFound());
        }
    }

    private String register(String email) throws Exception {
        String body = "{\"email\":\"" + email + "\",\"password\":\"password123\"}";
        var result = mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn();
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.accessToken");
    }

    @Test
    void cacheHitServesRedirectWithoutLoadingFromDatabase() throws Exception {
        createLink("zerodb", "10.0.0.1");

        mockMvc.perform(get("/zerodb").header("X-Forwarded-For", "10.0.0.1"))
            .andExpect(status().isFound())
            .andExpect(header().string("Location", "https://example.com/zerodb"));

        long loadsAfterColdRequest = statistics.getEntityLoadCount();
        assertThat(loadsAfterColdRequest).isGreaterThanOrEqualTo(1L);

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/zerodb").header("X-Forwarded-For", "10.0.0.1"))
                .andExpect(status().isFound());
        }

        assertThat(statistics.getEntityLoadCount()).isEqualTo(loadsAfterColdRequest);
    }

    @Test
    void bloomFilterBlocksUnknownCodeBeforeDatabase() throws Exception {
        statistics.clear();

        mockMvc.perform(get("/certainlyabsent").header("X-Forwarded-For", "10.0.0.2"))
            .andExpect(status().isNotFound());

        assertThat(statistics.getEntityLoadCount()).isZero();
    }

    @Test
    void concurrentColdRequestsCollapseIntoOneDatabaseLoad() throws Exception {
        createLink("singleflight", "10.0.0.3");
        statistics.clear();

        int concurrency = 8;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger redirects = new AtomicInteger();
        List<Throwable> failures = new ArrayList<>();

        for (int i = 0; i < concurrency; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    int status = mockMvc.perform(get("/singleflight").header("X-Forwarded-For", "10.0.0.3"))
                        .andReturn().getResponse().getStatus();
                    if (status == 302) {
                        redirects.incrementAndGet();
                    }
                } catch (Throwable ex) {
                    synchronized (failures) {
                        failures.add(ex);
                    }
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(failures).isEmpty();
        assertThat(redirects.get()).isEqualTo(concurrency);
        assertThat(statistics.getEntityLoadCount()).isLessThanOrEqualTo(2L);
    }

    @Test
    void freshlyCreatedCodeIsImmediatelyResolvable() throws Exception {
        createLink("freshcode", "10.0.0.4");

        mockMvc.perform(get("/freshcode").header("X-Forwarded-For", "10.0.0.4"))
            .andExpect(status().isFound())
            .andExpect(header().string("Location", "https://example.com/freshcode"));
    }

    @Test
    void staleCachedEntryWithPastExpiryNeverAnswers302() throws Exception {
        createLink("stalecache", "10.0.0.5");
        mockMvc.perform(get("/stalecache").header("X-Forwarded-For", "10.0.0.5"))
            .andExpect(status().isFound());
        Awaitility.await().atMost(5, TimeUnit.SECONDS).until(() ->
            Boolean.TRUE.equals(cacheRedisTemplate.hasKey("urlshortener:url:stalecache")));

        // Simulate a cache entry that survived past the link lifetime: the absolute expiry inside the
        // entry must win over the cache TTL.
        UrlCacheEntry stale = UrlCacheEntry.builder()
            .id(1L)
            .longUrl("https://example.com/stalecache")
            .active(true)
            .expiresAt(Instant.now().minusSeconds(30))
            .build();
        cacheRedisTemplate.opsForValue().set("urlshortener:url:stalecache", stale);

        mockMvc.perform(get("/stalecache").header("X-Forwarded-For", "10.0.0.5"))
            .andExpect(status().isGone());
    }

    @Test
    void existingCodeStaysResolvableWhileBloomFilterRebuilds() throws Exception {
        createLink("rebuildcase", "10.0.0.7");

        Thread rebuild = new Thread(bloomFilter::rebuild, "test-bloom-rebuild");
        rebuild.start();

        // Requests issued while the filter is not ready must fall through to the database instead of
        // being rejected as "not found".
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(get("/rebuildcase").header("X-Forwarded-For", "10.0.0.7"))
                .andExpect(status().isFound());
        }
        rebuild.join(30_000);

        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(bloomFilter::isReady);
        mockMvc.perform(get("/rebuildcase").header("X-Forwarded-For", "10.0.0.7"))
            .andExpect(status().isFound());
    }

    @Test
    void createRateLimitReturnsRetryAfterHeader() throws Exception {
        String clientIp = "10.0.0.6";
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/v1/urls")
                    .header("X-Forwarded-For", clientIp)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"longUrl\":\"https://example.com/rl-fixed-" + i + "\"}"))
                .andExpect(status().isCreated());
        }

        mockMvc.perform(post("/api/v1/urls")
                .header("X-Forwarded-For", clientIp)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/rl-fixed-over\"}"))
            .andExpect(status().is(429))
            .andExpect(header().exists("Retry-After"));
    }
}
