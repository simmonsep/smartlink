package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.simmonsep.smartlink.event.ClickEventConsumer;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Acceptance A04 (semantics) against real PostgreSQL: the batch consumer is invoked directly with the
 * records a broker would deliver, so redelivery and duplicate suppression are exercised deterministically
 * without depending on broker timing. The broker hop itself is evidenced by the compose demo.
 *
 * <p>Asserted behaviour: one row per event id, redelivery changes nothing, an additional new event in a
 * redelivered batch is stored, {@code urls.click_count} follows only the rows actually inserted, the offset
 * is acknowledged once per batch after the transaction committed, and a malformed record is diverted to the
 * dead letter topic instead of poisoning the batch.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
        "app.event.consumer-auto-startup=false",
        "app.bloom.rebuild-on-startup=false"
    }
)
@Testcontainers
class ClickEventPipelineTest {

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
    private KafkaTemplate<String, String> accessEventKafkaTemplate;

    @Autowired
    private ClickEventConsumer consumer;

    @Autowired
    @MockitoSpyBean
    private JdbcTemplate jdbcTemplate;

    private static final long URL_ID = 9001L;

    @BeforeEach
    void setUp() {
        when(accessEventKafkaTemplate.send(anyString(), any(), any()))
            .thenReturn(CompletableFuture.completedFuture(null));
        jdbcTemplate.update("delete from click_events");
        jdbcTemplate.update("delete from urls");
        jdbcTemplate.update("""
            insert into urls (id, short_code, long_url, click_count, is_active, created_at)
            values (?, 'pipetest', 'https://example.com/pipe', 0, true, now())
            """, URL_ID);
    }

    private ConsumerRecord<String, String> record(String eventId, Instant occurredAt, String referrer) {
        return record(eventId, URL_ID, 0L, occurredAt, referrer);
    }

    private ConsumerRecord<String, String> record(String eventId, long urlId, long offset,
                                                  Instant occurredAt, String referrer) {
        String payload = """
            {"eventId":"%s","urlId":%d,"occurredAt":"%s","referrer":%s,"userAgent":null,"ipHash":null}
            """.formatted(eventId, urlId, occurredAt, referrer == null ? "null" : "\"" + referrer + "\"");
        return new ConsumerRecord<>("smartlink.url-clicks.v1", 2, offset, String.valueOf(urlId), payload);
    }

    private long eventCount() {
        Long count = jdbcTemplate.queryForObject("select count(*) from click_events", Long.class);
        return count == null ? 0 : count;
    }

    private long clickCount() {
        Long count = jdbcTemplate.queryForObject("select click_count from urls where id = ?", Long.class, URL_ID);
        return count == null ? 0 : count;
    }

    @Test
    void batchIsStoredAndRedeliveryDoesNotDoubleCount() {
        Instant now = Instant.now();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        List<ConsumerRecord<String, String>> batch = List.of(
            record(first, now, "https://twitter.com"),
            record(second, now, "https://twitter.com"),
            record(UUID.randomUUID().toString(), now, null)
        );

        Acknowledgment acknowledgment = mock(Acknowledgment.class);
        consumer.onBatch(batch, acknowledgment);

        assertThat(eventCount()).isEqualTo(3);
        assertThat(clickCount()).isEqualTo(3);

        // Redelivery of the same batch (crash between commit and ack): nothing may be counted twice.
        consumer.onBatch(batch, acknowledgment);
        assertThat(eventCount()).isEqualTo(3);
        assertThat(clickCount()).isEqualTo(3);

        // A redelivered batch that also carries one new event stores only the new one.
        List<ConsumerRecord<String, String>> redeliveryPlusOne = List.of(
            record(first, now, "https://twitter.com"),
            record(UUID.randomUUID().toString(), now, null)
        );
        consumer.onBatch(redeliveryPlusOne, acknowledgment);

        assertThat(eventCount()).isEqualTo(4);
        assertThat(clickCount()).isEqualTo(4);
        verify(acknowledgment, times(3)).acknowledge();
    }


    /**
     * A permanent failure (the event points at a link that does not exist, so the insert violates the
     * foreign key) must not take the whole batch down and must not discard the valid records next to it.
     *
     * <p>The offending record alone goes to the dead letter topic, the valid records of the same batch
     * are stored and counted, and the batch is acknowledged once so the offset moves forward.</p>
     */
    @Test
    void permanentFailureIsIsolatedWithoutLosingTheValidRecordsOfTheBatch() {
        Instant now = Instant.now();
        String good = UUID.randomUUID().toString();
        String alsoGood = UUID.randomUUID().toString();
        String poison = UUID.randomUUID().toString();

        ConsumerRecord<String, String> poisonRecord = record(poison, 987_654_321L, 7L, now, null);
        List<ConsumerRecord<String, String>> batch = List.of(
            record(good, now, "https://twitter.com"),
            poisonRecord,
            record(alsoGood, now, null)
        );

        Acknowledgment acknowledgment = mock(Acknowledgment.class);
        consumer.onBatch(batch, acknowledgment);

        // The two valid events are stored, the poison one is not.
        assertThat(eventCount()).isEqualTo(2);
        assertThat(clickCount()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
            "select count(*) from click_events where event_id = ?::uuid", Long.class, poison)).isZero();

        // Only the poison record is diverted, with its original coordinates.
        verify(accessEventKafkaTemplate, times(1)).send(
            org.mockito.ArgumentMatchers.eq("smartlink.url-clicks.v1.DLT"), any(), any());
        org.mockito.ArgumentCaptor<String> payload =
            org.mockito.ArgumentCaptor.forClass(String.class);
        verify(accessEventKafkaTemplate).send(
            org.mockito.ArgumentMatchers.eq("smartlink.url-clicks.v1.DLT"), any(), payload.capture());
        assertThat(payload.getValue()).contains(poison).doesNotContain(good).doesNotContain(alsoGood);

        // The batch is acknowledged once: the offset advances past both the poison and the good records.
        verify(acknowledgment, times(1)).acknowledge();
    }

    /**
     * A transient failure (the database is momentarily unavailable) must not be treated as permanent:
     * the batch stays unacknowledged so the broker redelivers it.
     */
    @Test
    void transientFailureLeavesTheBatchUnacknowledged() {
        Instant now = Instant.now();
        List<ConsumerRecord<String, String>> batch = List.of(
            record(UUID.randomUUID().toString(), now, null)
        );

        Acknowledgment acknowledgment = mock(Acknowledgment.class);
        org.mockito.Mockito.doThrow(new org.springframework.dao.DataAccessResourceFailureException("database is down"))
            .when(jdbcTemplate).batchUpdate(anyString(), org.mockito.ArgumentMatchers.<List<Object[]>>any());

        // The listener lets the exception through: in production the error handler catches it, keeps the
        // offset where it is and retries. The listener itself must neither acknowledge nor dead-letter it.
        assertThatThrownBy(() -> consumer.onBatch(batch, acknowledgment))
            .isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);

        assertThat(eventCount()).isZero();
        verify(acknowledgment, never()).acknowledge();
        verify(accessEventKafkaTemplate, never()).send(anyString(), any(), any());
    }

    @Test
    void malformedRecordIsDivertedWithoutFailingTheBatch() {
        Instant now = Instant.now();
        ConsumerRecord<String, String> broken =
            new ConsumerRecord<>("smartlink.url-clicks.v1", 0, 1L, String.valueOf(URL_ID), "not-json");
        List<ConsumerRecord<String, String>> batch = List.of(
            record(UUID.randomUUID().toString(), now, null),
            broken
        );

        Acknowledgment acknowledgment = mock(Acknowledgment.class);
        consumer.onBatch(batch, acknowledgment);

        assertThat(eventCount()).isEqualTo(1);
        verify(accessEventKafkaTemplate).send(org.mockito.ArgumentMatchers.eq("smartlink.url-clicks.v1.DLT"),
            any(), any());
        verify(acknowledgment).acknowledge();
    }
}
