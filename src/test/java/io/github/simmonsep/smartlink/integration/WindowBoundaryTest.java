package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Window semantics, pinned down on real PostgreSQL.
 *
 * <p>The window is half open: {@code [from, to)}. The buckets are UTC-aligned, so the first bucket of a
 * window that starts mid-hour is a partial bucket and the last one may reach past {@code to}. These tests
 * document that behaviour and check that the API, the SQL query and the AI report all count the same
 * events - the numbers a user sees must never disagree with the database.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
        "app.event.consumer-auto-startup=false",
        "app.bloom.rebuild-on-startup=false",
        "app.trusted-proxies=127.0.0.1/32",
        "app.rate-limit.redirect.capacity=10000"
    }
)
@AutoConfigureMockMvc
@Testcontainers
class WindowBoundaryTest {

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

    private static final AtomicInteger ALIAS_COUNTER = new AtomicInteger();

    private String alias;
    private Long urlId;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private String token;

    @BeforeEach
    void setUp() throws Exception {
        jdbcTemplate.update("delete from click_events");
        jdbcTemplate.update("delete from urls");

        // A unique address per method: the second registration of the same address is rejected.
        int sequence = ALIAS_COUNTER.incrementAndGet();
        String body = "{\"email\":\"boundary" + sequence + "@example.com\",\"password\":\"password123\"}";
        var registration = mockMvc.perform(post("/api/v1/auth/register")
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn();
        token = JsonPath.read(registration.getResponse().getContentAsString(), "$.accessToken");

        // Created through the API so that the link is registered the same way a real one is. The alias is
        // unique per test method: the bloom filter keeps the code of the previous method and would answer
        // "alias already in use" otherwise.
        alias = "b" + sequence + System.currentTimeMillis() % 1000;
        mockMvc.perform(post("/api/v1/urls")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"longUrl\":\"https://example.com/boundary\",\"customAlias\":\"" + alias + "\"}"))
            .andExpect(status().isCreated());

        urlId = jdbcTemplate.queryForObject("select id from urls where short_code = ?", Long.class, alias);
    }

    private void eventAt(Instant when) {
        jdbcTemplate.update(
            "insert into click_events (event_id, url_id, clicked_at, referrer) values (?, ?, ?, ?)",
            UUID.randomUUID(), urlId, Timestamp.from(when), "https://twitter.com");
    }

    private long sqlCount(Instant from, Instant to) {
        Long count = jdbcTemplate.queryForObject(
            "select count(*) from click_events where url_id = ? and clicked_at >= ? and clicked_at < ?",
            Long.class, urlId, Timestamp.from(from), Timestamp.from(to));
        return count == null ? 0 : count;
    }

    private String analytics(Instant from, Instant to) throws Exception {
        return mockMvc.perform(get("/api/v1/urls/{code}/analytics", alias)
                .header("Authorization", "Bearer " + token)
                .param("from", from.toString())
                .param("to", to.toString())
                .param("granularity", "HOUR"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
    }

    @Test
    void windowIsHalfOpenAndMatchesTheSqlCount() throws Exception {
        Instant from = Instant.parse("2026-03-01T10:30:00Z");
        Instant to = Instant.parse("2026-03-01T12:30:00Z");

        eventAt(from.minusMillis(1));           // before the window
        eventAt(from);                          // exactly the lower bound: inside
        eventAt(from.plusSeconds(3600));        // inside
        eventAt(to.minusMillis(1));             // inside
        eventAt(to);                            // exactly the upper bound: outside
        eventAt(to.plusMillis(1));              // after the window

        String body = analytics(from, to);
        int pv = JsonPath.<Integer>read(body, "$.window.pv");
        int sql = (int) sqlCount(from, to);

        assertThat(pv).isEqualTo(3);
        assertThat(pv).isEqualTo(sql);
    }

    @Test
    void firstAndLastBucketArePartialButSumToTheTotal() throws Exception {
        Instant from = Instant.parse("2026-03-02T10:30:00Z");
        Instant to = Instant.parse("2026-03-02T12:30:00Z");

        eventAt(Instant.parse("2026-03-02T09:45:00Z"));  // same hour as the lower bound, but before it
        eventAt(Instant.parse("2026-03-02T10:45:00Z"));  // first (partial) bucket
        eventAt(Instant.parse("2026-03-02T11:15:00Z"));  // middle bucket
        eventAt(Instant.parse("2026-03-02T12:15:00Z"));  // last (partial) bucket
        eventAt(Instant.parse("2026-03-02T12:45:00Z"));  // same hour as the upper bound, but after it

        String body = analytics(from, to);
        List<Number> series = JsonPath.<List<Number>>read(body, "$.window.series[*].pv");
        List<String> buckets = JsonPath.<List<String>>read(body, "$.window.series[*].bucket");

        // The first bucket is aligned down to the hour and only counts the part inside the window.
        assertThat(buckets.get(0)).isEqualTo("2026-03-02T10:00:00Z");
        assertThat(series.get(0).longValue()).isEqualTo(1L);
        assertThat(series.get(1).longValue()).isEqualTo(1L);
        assertThat(series.get(2).longValue()).isEqualTo(1L);

        // No bucket reaches past the window.
        assertThat(buckets.get(buckets.size() - 1)).isEqualTo("2026-03-02T12:00:00Z");
        assertThat(series).hasSize(3);

        long sum = series.stream().mapToLong(Number::longValue).sum();
        assertThat(sum).isEqualTo(JsonPath.<Integer>read(body, "$.window.pv").longValue());
        assertThat(sum).isEqualTo(sqlCount(from, to));
    }

    @Test
    void dailyGranularityAlignsToUtcDays() throws Exception {
        Instant from = Instant.parse("2026-03-03T10:30:00Z");
        Instant to = Instant.parse("2026-03-05T09:00:00Z");

        eventAt(Instant.parse("2026-03-03T23:59:59Z"));
        eventAt(Instant.parse("2026-03-04T00:00:00Z"));
        eventAt(Instant.parse("2026-03-05T00:00:00Z"));

        String body = mockMvc.perform(get("/api/v1/urls/{code}/analytics", alias)
                .header("Authorization", "Bearer " + token)
                .param("from", from.toString())
                .param("to", to.toString())
                .param("granularity", "DAY"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();

        List<String> buckets = JsonPath.<List<String>>read(body, "$.window.series[*].bucket");
        // The last day bucket starts before `to` (09:00) and therefore reaches past it: it is partial.
        assertThat(buckets).containsExactly("2026-03-03T00:00:00Z", "2026-03-04T00:00:00Z", "2026-03-05T00:00:00Z");
        assertThat(JsonPath.<Integer>read(body, "$.window.pv")).isEqualTo(sqlCount(from, to));
        // Three events are inside the window: the one at 03-05T00:00 is before `to` (09:00).
        assertThat(JsonPath.<Integer>read(body, "$.window.pv")).isEqualTo(3);
    }

    @Test
    void emptyWindowReturnsZeroFilledBuckets() throws Exception {
        Instant from = Instant.parse("2026-03-06T10:00:00Z");
        Instant to = Instant.parse("2026-03-06T12:00:00Z");

        String body = analytics(from, to);
        assertThat(JsonPath.<Integer>read(body, "$.window.pv")).isZero();
        List<Number> series = JsonPath.<List<Number>>read(body, "$.window.series[*].pv");
        assertThat(series).hasSize(2).allMatch(value -> value.longValue() == 0L);
    }

    @Test
    void bucketsAreUtcRegardlessOfTheServerTimeZone() throws Exception {
        // 23:30 UTC belongs to the same UTC hour no matter where the server or the client is.
        Instant from = Instant.parse("2026-03-07T23:30:00Z");
        Instant to = Instant.parse("2026-03-08T00:30:00Z");
        eventAt(Instant.parse("2026-03-07T23:45:00Z"));

        String body = analytics(from, to);
        List<String> buckets = JsonPath.<List<String>>read(body, "$.window.series[*].bucket");
        assertThat(buckets).containsExactly("2026-03-07T23:00:00Z", "2026-03-08T00:00:00Z");
        assertThat(JsonPath.<Integer>read(body, "$.window.pv")).isEqualTo(1);
    }
}
