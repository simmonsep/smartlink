package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A06 contract tests with a stubbed model: whatever the provider returns, the report either validates or
 * degrades to a stable status while keeping the server-rendered facts and evidence.
 *
 * <p>Covered: unparseable JSON, missing citation on a finding, unknown evidence id, null entries inside the
 * lists, blank finding text, a valid narrative, and a model that outlives the configured timeout.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
        "app.ai.mode=deepseek",
        "app.ai.timeout=400ms",
        "app.event.consumer-auto-startup=false",
        "app.bloom.rebuild-on-startup=false"
    }
)
@AutoConfigureMockMvc
@Testcontainers
class AiOutputValidationTest {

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
    private JdbcTemplate jdbcTemplate;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        when(chatModel.getDefaultOptions()).thenReturn(ChatOptions.builder().build());

        jdbcTemplate.update("delete from click_events");
        jdbcTemplate.update("delete from urls");
        jdbcTemplate.update("delete from users");

        // Register returns the token itself: the login tier (5/min per address) would otherwise run out
        // across the seven cases in this class.
        String body = "{\"email\":\"contract@example.com\",\"password\":\"password123\"}";
        MvcResult registration = mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn();
        token = JsonPath.read(registration.getResponse().getContentAsString(), "$.accessToken");

        mockMvc.perform(post("/api/v1/urls")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/contract\",\"customAlias\":\"contract\"}"))
            .andExpect(status().isCreated());

        Long urlId = jdbcTemplate.queryForObject(
            "select id from urls where short_code = 'contract'", Long.class);
        for (int i = 0; i < 25; i++) {
            jdbcTemplate.update(
                "insert into click_events (event_id, url_id, clicked_at, referrer) values (?, ?, ?, ?)",
                UUID.randomUUID(), urlId, Timestamp.from(Instant.now().minusSeconds(600 + i)), null);
        }
    }

    private void respondWith(String content) {
        when(chatModel.call(any(Prompt.class))).thenReturn(
            new ChatResponse(List.of(new Generation(new AssistantMessage(content)))));
    }

    private void respondSlowly() {
        when(chatModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            TimeUnit.MILLISECONDS.sleep(2_000);
            return new ChatResponse(List.of(new Generation(new AssistantMessage("{}"))));
        });
    }

    private String analyse() throws Exception {
        return mockMvc.perform(post("/api/ai/analysis")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"shortKey\":\"contract\",\"question\":\"窗口内发生了什么？\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
    }

    @Test
    void unparsableJsonIsRejectedButFactsSurvive() throws Exception {
        respondWith("这不是 JSON，只是一段 Markdown");

        String body = analyse();
        assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("INVALID_MODEL_OUTPUT");
        assertThat(JsonPath.<Integer>read(body, "$.facts.pv")).isEqualTo(25);
        assertThat(JsonPath.<List<String>>read(body, "$.evidence[*].id")).containsExactly("E1", "E2", "E3", "E4");
        assertThat(JsonPath.<List<String>>read(body, "$.findings")).isEmpty();
    }

    @Test
    void findingWithoutCitationIsRejected() throws Exception {
        respondWith("""
            {"summary":"有增长","findings":[{"text":"PV 上升","evidenceIds":[]}],"limitations":[],"evidenceIds":[]}
            """);

        String body = analyse();
        assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("INVALID_MODEL_OUTPUT");
        assertThat(JsonPath.<List<String>>read(body, "$.limitations"))
            .anyMatch(text -> text.contains("cites no evidence"));
        assertThat(JsonPath.<Integer>read(body, "$.facts.pv")).isEqualTo(25);
    }

    @Test
    void unknownEvidenceIdIsRejected() throws Exception {
        respondWith("""
            {"summary":"有增长","findings":[{"text":"PV 上升","evidenceIds":["E9"]}],"limitations":[]}
            """);

        String body = analyse();
        assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("INVALID_MODEL_OUTPUT");
        assertThat(JsonPath.<String>read(body, "$.summary")).contains("窗口");
    }

    @Test
    void nullEntriesInsideListsAreRejected() throws Exception {
        respondWith("""
            {"summary":"有增长","findings":[null],"limitations":[],"evidenceIds":[]}
            """);
        assertThat(JsonPath.<String>read(analyse(), "$.status")).isEqualTo("INVALID_MODEL_OUTPUT");

        respondWith("""
            {"summary":"有增长","findings":[{"text":"PV 上升","evidenceIds":[null]}],"limitations":[]}
            """);
        assertThat(JsonPath.<String>read(analyse(), "$.status")).isEqualTo("INVALID_MODEL_OUTPUT");
    }

    @Test
    void blankFindingTextIsRejected() throws Exception {
        respondWith("""
            {"summary":"有增长","findings":[{"text":"  ","evidenceIds":["E1"]}],"limitations":[]}
            """);

        String body = analyse();
        assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("INVALID_MODEL_OUTPUT");
        assertThat(JsonPath.<List<String>>read(body, "$.limitations"))
            .anyMatch(text -> text.contains("has no text"));
    }

    @Test
    void validNarrativeIsAcceptedAndKeepsTheServerFacts() throws Exception {
        respondWith("""
            {"summary":"窗口 PV 为 25，基线为 0，因此规则判定数据不足。",
             "findings":[{"text":"当前窗口 PV 为 25（E1）。","evidenceIds":["E1"]}],
             "limitations":["缺少来源维度"],"evidenceIds":["E1","E3"]}
            """);

        String body = analyse();
        assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("INSUFFICIENT_DATA");
        assertThat(JsonPath.<Integer>read(body, "$.facts.pv")).isEqualTo(25);
        assertThat(JsonPath.<String>read(body, "$.findings[0].text")).contains("25");
        assertThat(JsonPath.<List<String>>read(body, "$.limitations"))
            .anyMatch(text -> text.contains("模型表述"));
    }

    /**
     * The same window must be counted identically by the statistics endpoint, by the SQL query and by the
     * report the model receives: the narrative is generated on top of those numbers, so a mismatch would
     * make the report describe something the database does not contain.
     */
    @Test
    void reportFactsMatchTheApiAndTheSqlCount() throws Exception {
        respondWith("{\"summary\":\"窗口内的访问量已取自服务端证据。\","
            + "\"findings\":[{\"text\":\"当前窗口 PV 为 25（E1）。\",\"evidenceIds\":[\"E1\"]}],"
            + "\"limitations\":[],\"evidenceIds\":[\"E1\"]}");

        String body = analyse();
        int factsPv = JsonPath.<Integer>read(body, "$.facts.pv");

        Integer sqlPv = jdbcTemplate.queryForObject(
            "select count(*) from click_events ce join urls u on u.id = ce.url_id "
                + "where u.short_code = 'contract' and ce.clicked_at >= now() - interval '24 hours'",
            Integer.class);

        String analytics = mockMvc.perform(get("/api/v1/urls/{code}/analytics", "contract")
                .header("Authorization", "Bearer " + token)
                .param("granularity", "HOUR"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        int apiPv = JsonPath.<Integer>read(analytics, "$.window.pv");

        assertThat(factsPv).isEqualTo(sqlPv);
        assertThat(factsPv).isEqualTo(apiPv);
        assertThat(factsPv).isEqualTo(25);
    }

    @Test
    void slowModelIsReportedAsTimeout() throws Exception {
        respondSlowly();

        String body = analyse();
        assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("MODEL_TIMEOUT");
        assertThat(JsonPath.<Integer>read(body, "$.facts.pv")).isEqualTo(25);
        assertThat(JsonPath.<List<String>>read(body, "$.evidence[*].id")).hasSize(4);
    }
}
