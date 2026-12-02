package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Acceptance A06 (offline part): the analysis endpoint runs the real ChatClient tool-calling loop against the
 * deterministic offline model, and the report is assembled from server evidence.
 *
 * <p>Asserted: a report with server evidence ids, facts equal to the persisted events, every cited id present
 * in the evidence list, and an explicit {@code INSUFFICIENT_DATA} status when the window is empty.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
        "app.event.consumer-auto-startup=false",
        "app.bloom.rebuild-on-startup=false"
    }
)
@AutoConfigureMockMvc
@Testcontainers
class AiAnalysisTest {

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

    private static final String FROM = "2026-01-01T00:00:00Z";
    private static final String TO = "2026-01-02T00:00:00Z";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        jdbcTemplate.update("delete from click_events");
        jdbcTemplate.update("delete from urls");
        jdbcTemplate.update("delete from users");

        String body = "{\"email\":\"ai@example.com\",\"password\":\"password123\"}";
        mockMvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated());
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk()).andReturn();
        token = JsonPath.read(login.getResponse().getContentAsString(), "$.accessToken");

        mockMvc.perform(post("/api/v1/urls")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/ai\",\"customAlias\":\"ailink\"}"))
            .andExpect(status().isCreated());
    }

    private void seedEvents(int count, int baselineCount) {
        Long urlId = jdbcTemplate.queryForObject("select id from urls where short_code = 'ailink'", Long.class);
        Instant windowStart = Instant.parse(FROM);
        Instant baselineStart = Instant.parse("2025-12-31T00:00:00Z");

        for (int i = 0; i < count; i++) {
            insertEvent(urlId, windowStart.plusSeconds(3600L + i));
        }
        for (int i = 0; i < baselineCount; i++) {
            insertEvent(urlId, baselineStart.plusSeconds(3600L + i));
        }
    }

    private void insertEvent(Long urlId, Instant occurredAt) {
        jdbcTemplate.update(
            "insert into click_events (event_id, url_id, clicked_at, referrer) values (?, ?, ?, ?)",
            UUID.randomUUID(), urlId, Timestamp.from(occurredAt), "https://twitter.com");
    }

    @Test
    void offlineModelProducesEvidenceBackedReport() throws Exception {
        seedEvents(45, 25);

        MvcResult result = mockMvc.perform(post("/api/ai/analysis")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"shortKey\":\"ailink\",\"from\":\"" + FROM + "\",\"to\":\"" + TO
                    + "\",\"question\":\"这个短链在窗口内的流量有什么变化？\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("SUCCESS"))
            .andExpect(jsonPath("$.facts.pv").value(45))
            .andExpect(jsonPath("$.facts.baselinePv").value(25))
            .andExpect(jsonPath("$.evidence.length()").value(4))
            .andReturn();

        String body = result.getResponse().getContentAsString();
        List<String> evidenceIds = JsonPath.read(body, "$.evidence[*].id");
        assertThat(evidenceIds).containsExactly("E1", "E2", "E3", "E4");

        List<List<String>> cited = JsonPath.read(body, "$.findings[*].evidenceIds");
        assertThat(cited).isNotEmpty();
        cited.forEach(ids -> assertThat(evidenceIds).containsAll(ids));

        String summary = JsonPath.read(body, "$.summary");
        assertThat(summary).isNotBlank();
    }

    @Test
    void emptyWindowReturnsInsufficientData() throws Exception {
        mockMvc.perform(post("/api/ai/analysis")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"shortKey\":\"ailink\",\"from\":\"" + FROM + "\",\"to\":\"" + TO
                    + "\",\"question\":\"窗口内有流量吗？\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("INSUFFICIENT_DATA"))
            .andExpect(jsonPath("$.facts.pv").value(0))
            .andExpect(jsonPath("$.evidence.length()").value(4));
    }

    @Test
    void missingQuestionIsRejected() throws Exception {
        mockMvc.perform(post("/api/ai/analysis")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"shortKey\":\"ailink\",\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\"}"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void unauthenticatedAnalysisIsRejected() throws Exception {
        mockMvc.perform(post("/api/ai/analysis")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"shortKey\":\"ailink\",\"from\":\"" + FROM + "\",\"to\":\"" + TO
                    + "\",\"question\":\"q\"}"))
            .andExpect(status().isUnauthorized());
    }
}
