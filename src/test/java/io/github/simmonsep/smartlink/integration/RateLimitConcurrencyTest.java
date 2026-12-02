package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The creation quota must be atomic under concurrency.
 *
 * <p>The quota lives in Redis and is enforced by a Lua script (INCR + PEXPIRE + PTTL in one round trip).
 * If that script were not atomic, parallel requests could all read the same counter and let more requests
 * through than the quota allows. This test fires more concurrent creations than the quota allows and
 * checks that exactly the quota is granted - the rest are rejected with 429.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
        "app.rate-limit.anonymous-create.capacity=3",
        "app.rate-limit.anonymous-create.period=1m",
        "app.rate-limit.login.capacity=100",
        "app.bloom.rebuild-on-startup=false",
        "app.trusted-proxies=127.0.0.1/32"
    }
)
@AutoConfigureMockMvc
@Testcontainers
class RateLimitConcurrencyTest {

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

    private static final int CAPACITY = 3;
    private static final int CONCURRENT = 20;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private org.springframework.data.redis.connection.RedisConnectionFactory redisConnectionFactory;

    @BeforeEach
    void resetQuota() {
        // The quota lives in Redis, so it has to be cleared between runs. Only the quota keys are touched:
        // the bloom filter shares the same Redis and must survive.
        try (var connection = redisConnectionFactory.getConnection()) {
            byte[] pattern = "urlshortener:ratelimit:*".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var keys = connection.keyCommands().keys(pattern);
            if (keys != null && !keys.isEmpty()) {
                connection.keyCommands().del(keys.toArray(new byte[0][]));
            }
        }
    }

    @Test
    void exactlyTheQuotaIsGrantedUnderConcurrency() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(CONCURRENT);
        CountDownLatch startLine = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try {
            List<Callable<Void>> calls = java.util.stream.IntStream.range(0, CONCURRENT)
                .<Callable<Void>>mapToObj(index -> () -> {
                    startLine.await(5, TimeUnit.SECONDS);
                    int code = mockMvc.perform(post("/api/v1/urls")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"longUrl\":\"https://example.com/concurrent-" + index + "\"}"))
                        .andReturn().getResponse().getStatus();
                    if (code == 201) {
                        created.incrementAndGet();
                    } else if (code == 429) {
                        rejected.incrementAndGet();
                    }
                    return null;
                })
                .toList();

            List<Future<Void>> futures = calls.stream().map(executor::submit).toList();
            startLine.countDown();
            for (Future<Void> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(created.get())
            .as("the quota must be granted exactly once per slot, even under concurrency")
            .isEqualTo(CAPACITY);
        assertThat(rejected.get()).isEqualTo(CONCURRENT - CAPACITY);
    }

    @Test
    void aRejectedRequestCarriesTheRetryAfterHint() throws Exception {
        for (int i = 0; i < CAPACITY; i++) {
            mockMvc.perform(post("/api/v1/urls")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"longUrl\":\"https://example.com/hint-" + i + "\"}"))
                .andExpect(status().isCreated());
        }

        mockMvc.perform(post("/api/v1/urls")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/hint-overflow\"}"))
            .andExpect(status().isTooManyRequests())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                .header().string("Retry-After", org.hamcrest.Matchers.matchesPattern("\\d+")));
    }
}
