package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.dockerjava.api.DockerClient;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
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
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Acceptance A03 (failure path) and part of A04: a Redis outage must degrade visibly, never silently.
 *
 * <p>The outage is produced with {@code docker pause}: the container keeps its published port, but every
 * command hangs until the 300 ms client timeout fires. That is closer to a real network partition than
 * stopping the container (which re-maps the host port and would invalidate the test wiring).</p>
 *
 * <p>Expected behaviour: while the budget lasts the redirect is served from PostgreSQL; afterwards the
 * endpoint answers {@code 503}. It must never answer {@code 404} (which would claim the link is
 * unknown), never {@code 500}, and must recover on its own once Redis answers again.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
        // These tests separate clients with X-Forwarded-For, so the test client is declared a trusted proxy.
        "app.trusted-proxies=127.0.0.1/32",
        // 0 makes the outage visible for every request. With a non-zero budget the outcome depends on
        // how many requests land in the same wall-clock second (the budget resets per second), which
        // made the 503 assertion depend on timing. The bounded-fallback arithmetic itself is covered
        // by DbFallbackBudgetTest.
        "app.cache.db-fallback-budget-per-second=0",
        "app.rate-limit.redirect.capacity=10000"
    }
)
@AutoConfigureMockMvc
@Testcontainers
class RedisOutageTest {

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

    private DockerClient docker;

    @BeforeEach
    void setUp() throws Exception {
        docker = DockerClientFactory.instance().client();
        resumeRedis();
        assertThat(createOutageLink()).isIn(201, 409);
        Awaitility.await().atMost(30, TimeUnit.SECONDS).untilAsserted(() ->
            mockMvc.perform(get("/outagelink").header("X-Forwarded-For", "10.1.0.9"))
                .andExpect(status().isFound()));
    }

    @AfterEach
    void tearDown() {
        resumeRedis();
    }

    private int createOutageLink() throws Exception {
        return mockMvc.perform(post("/api/v1/urls")
                .header("X-Forwarded-For", "10.1.0.9")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/outage\",\"customAlias\":\"outagelink\"}"))
            .andReturn().getResponse().getStatus();
    }

    private void pauseRedis() {
        docker.pauseContainerCmd(redis.getContainerId()).exec();
    }

    private void resumeRedis() {
        try {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        } catch (RuntimeException ex) {
            // Container was already running.
        }
    }

    @Test
    void redisOutageDegradesToServiceUnavailableNotNotFound() throws Exception {
        pauseRedis();

        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            statuses.add(mockMvc.perform(get("/outagelink").header("X-Forwarded-For", "10.1.0.1"))
                .andReturn().getResponse().getStatus());
        }

        // The invariant that matters: a cache outage must never be reported as "not found" and must
        // never surface as a 500. With no fallback budget every redirect is refused with 503.
        assertThat(statuses).doesNotContain(404, 500);
        assertThat(statuses).containsOnly(503);
    }

    @Test
    void redisRecoveryRestoresRedirects() throws Exception {
        pauseRedis();
        int duringOutage = mockMvc.perform(get("/outagelink").header("X-Forwarded-For", "10.1.0.2"))
            .andReturn().getResponse().getStatus();
        assertThat(duringOutage).isIn(302, 503);

        resumeRedis();

        Awaitility.await().atMost(30, TimeUnit.SECONDS).untilAsserted(() ->
            mockMvc.perform(get("/outagelink").header("X-Forwarded-For", "10.1.0.2"))
                .andExpect(status().isFound()));
    }
}
