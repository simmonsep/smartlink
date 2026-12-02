package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The analysis path must never take the redirect path down with it.
 *
 * <p>A slow or failing model is a degradation of one feature, not of the product: while the analysis is
 * waiting for the provider, redirects have to keep answering at full speed. The test measures the redirect
 * latency while a deliberately slow model call is in flight.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
        "app.ai.mode=deepseek",
        "app.ai.timeout=500ms",
        "app.event.consumer-auto-startup=false",
        "app.bloom.rebuild-on-startup=false",
        "app.trusted-proxies=127.0.0.1/32",
        "app.rate-limit.redirect.capacity=10000"
    }
)
@AutoConfigureMockMvc
@Testcontainers
class AiIsolationTest {

    /** Shared counter so that every test method uses a fresh registration address. */
    static final class AtomicIntegerHolder {
        static final java.util.concurrent.atomic.AtomicInteger NEXT =
            new java.util.concurrent.atomic.AtomicInteger();
    }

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

    @MockitoBean
    private ChatModel chatModel;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());

        // The bloom filter is shared through Redis and still knows the alias from the previous method;
        // removing the row is enough, because a bloom false positive is corrected by the database.
        jdbcTemplate.update("delete from urls where short_code = 'isolated'");

        // A unique address per method: registering the same address twice is rejected with 409.
        String body = "{\"email\":\"isolation" + AiIsolationTest.AtomicIntegerHolder.NEXT.incrementAndGet()
            + "@example.com\",\"password\":\"password123\"}";
        var registration = mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn();
        token = JsonPath.read(registration.getResponse().getContentAsString(), "$.accessToken");
        mockMvc.perform(post("/api/v1/urls")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/isolation\",\"customAlias\":\"isolated\"}"))
            .andExpect(status().isCreated());
    }

    @Test
    void aSlowModelDoesNotSlowTheRedirectPath() throws Exception {
        // The provider takes far longer than the configured timeout.
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            TimeUnit.SECONDS.sleep(5);
            return new ChatResponse(List.of(new Generation(new AssistantMessage("{}"))));
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> analysis = executor.submit(() -> mockMvc.perform(post("/api/ai/analysis")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shortKey\":\"isolated\",\"question\":\"流量如何？\"}"))
                    .andReturn().getResponse().getContentAsString());

            // While the analysis is stuck on the provider, the redirect path has to stay fast.
            long slowest = 0;
            for (int i = 0; i < 5; i++) {
                long start = System.nanoTime();
                mockMvc.perform(get("/isolated").header("X-Forwarded-For", "10.5.0.1"))
                    .andExpect(status().isFound());
                slowest = Math.max(slowest, (System.nanoTime() - start) / 1_000_000);
            }

            assertThat(slowest)
                .as("redirects must not wait for the model")
                .isLessThan(1_000);

            String body = analysis.get(30, TimeUnit.SECONDS);
            assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("MODEL_TIMEOUT");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aFailingModelDoesNotBreakTheRedirectPath() throws Exception {
        when(chatModel.call(any(Prompt.class))).thenThrow(new IllegalStateException("provider is down"));

        String body = mockMvc.perform(post("/api/ai/analysis")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"shortKey\":\"isolated\",\"question\":\"流量如何？\"}"))
            .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<String>read(body, "$.status"))
            .as("a provider failure degrades the report, it does not fail the request")
            .isIn("INVALID_MODEL_OUTPUT", "MODEL_TIMEOUT", "MODEL_UNAVAILABLE");
        // The facts are rendered by the server and stay available even when the model fails.
        assertThat(JsonPath.<Integer>read(body, "$.facts.pv")).isNotNegative();

        mockMvc.perform(get("/isolated").header("X-Forwarded-For", "10.5.0.2"))
            .andExpect(status().isFound());
    }
}
