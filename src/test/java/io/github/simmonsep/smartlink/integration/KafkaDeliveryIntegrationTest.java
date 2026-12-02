package io.github.simmonsep.smartlink.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * A04 delivery semantics against a <em>real</em> Kafka broker.
 *
 * <p>The pipeline is exercised end to end: the application produces to the topic, the broker stores it,
 * the listener consumes it and the row lands in PostgreSQL. Every wait is a bounded condition wait, never
 * a fixed sleep. The topic and the consumer group are isolated per run, so the test never touches the
 * data of a running deployment.</p>
 *
 * <p>Covered: a normal event becomes exactly one row, the same event id delivered twice is counted once,
 * a malformed record goes to the dead letter topic without stopping the batch, and a record that violates
 * a constraint is diverted on its own while its valid neighbours are still stored.</p>
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = {
        "app.event.consumer-auto-startup=true",
        "app.bloom.rebuild-on-startup=false"
    }
)
@Testcontainers
class KafkaDeliveryIntegrationTest {

    private static final String TOPIC = "smartlink.test.url-clicks";
    private static final String DLT = TOPIC + ".DLT";
    private static final String GROUP = "smartlink-stats-test";

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Container
    static KafkaContainer kafka = new KafkaContainer(
        org.testcontainers.utility.DockerImageName.parse("apache/kafka-native:3.8.0"));

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("app.event.topic", () -> TOPIC);
        registry.add("spring.kafka.consumer.group-id", () -> GROUP);
        // Bound explicitly instead of with @ServiceConnection: Spring Boot's connection details factory
        // does not know the Testcontainers 2.x Kafka container class.
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private long urlId;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("delete from click_events");
        jdbcTemplate.update("delete from urls");
        jdbcTemplate.update("""
            insert into urls (id, short_code, long_url, click_count, is_active, created_at)
            values (9100, 'kafkatest', 'https://example.com/kafkatest', 0, true, now())
            """);
        urlId = 9100L;
    }

    private Properties producerProperties() {
        Properties properties = new Properties();
        properties.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.put(ProducerConfig.ACKS_CONFIG, "all");
        return properties;
    }

    private void produce(String payload) {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProperties())) {
            producer.send(new ProducerRecord<>(TOPIC, "key", payload)).get(20, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("could not publish the test event", ex);
        }
    }

    private void produceAll(List<String> payloads) {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(producerProperties())) {
            for (String payload : payloads) {
                producer.send(new ProducerRecord<>(TOPIC, "key", payload)).get(20, TimeUnit.SECONDS);
            }
        } catch (Exception ex) {
            throw new IllegalStateException("could not publish the test events", ex);
        }
    }

    private String event(String eventId, Long targetUrlId) {
        return """
            {"eventId":"%s","urlId":%d,"occurredAt":"%s","referrer":"https://twitter.com",
             "userAgent":"test","ipHash":"test"}
            """.formatted(eventId, targetUrlId, Instant.now());
    }

    private long rowsOf(String eventId) {
        Long count = jdbcTemplate.queryForObject(
            "select count(*) from click_events where event_id = ?::uuid", Long.class, eventId);
        return count == null ? 0 : count;
    }

    private long clickCount() {
        Long count = jdbcTemplate.queryForObject("select click_count from urls where id = ?", Long.class, urlId);
        return count == null ? 0 : count;
    }

    /** Reads the dead letter topic until the predicate is satisfied or the timeout expires. */
    private List<String> drainDeadLetter(java.util.function.Predicate<List<String>> until, Duration timeout) {
        Properties properties = new Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "dlt-reader-" + UUID.randomUUID());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");

        List<String> received = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            consumer.subscribe(List.of(DLT));
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> record : records) {
                    received.add(record.value());
                }
                if (until.test(received)) {
                    return received;
                }
            }
        }
        return received;
    }

    @Test
    void eventTravelsThroughTheRealBrokerAndIsStoredOnce() {
        String eventId = UUID.randomUUID().toString();
        produce(event(eventId, urlId));

        Awaitility.await().atMost(30, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(rowsOf(eventId)).isEqualTo(1));
        assertThat(clickCount()).isEqualTo(1);
    }

    @Test
    void theSameEventIdDeliveredTwiceIsCountedOnce() {
        String eventId = UUID.randomUUID().toString();
        produce(event(eventId, urlId));
        Awaitility.await().atMost(30, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(rowsOf(eventId)).isEqualTo(1));

        // The same event id a second time: the unique index has to swallow it.
        produce(event(eventId, urlId));

        // Give the broker time to deliver the duplicate, then prove that nothing was added.
        Awaitility.await().during(Duration.ofSeconds(3)).atMost(30, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(rowsOf(eventId)).isEqualTo(1);
                assertThat(clickCount()).isEqualTo(1);
            });
    }

    @Test
    void malformedRecordGoesToTheDeadLetterTopicAndTheBatchContinues() {
        String good = UUID.randomUUID().toString();
        produceAll(List.of("this-is-not-json", event(good, urlId)));

        Awaitility.await().atMost(30, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(rowsOf(good)).isEqualTo(1));
        assertThat(clickCount()).isEqualTo(1);

        List<String> dead = drainDeadLetter(values -> values.stream().anyMatch(v -> v.contains("this-is-not-json")),
            Duration.ofSeconds(20));
        assertThat(dead).anyMatch(value -> value.contains("this-is-not-json"));
        assertThat(dead).noneMatch(value -> value.contains(good));
    }

    @Test
    void aRecordViolatingAConstraintIsDivertedOnItsOwnAndItsNeighboursAreStored() {
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        String poison = UUID.randomUUID().toString();

        // One batch: valid, permanently failing (the link does not exist), valid.
        produceAll(List.of(event(first, urlId), event(poison, 999_999_999L), event(second, urlId)));

        Awaitility.await().atMost(30, TimeUnit.SECONDS)
            .untilAsserted(() -> {
                assertThat(rowsOf(first)).isEqualTo(1);
                assertThat(rowsOf(second)).isEqualTo(1);
            });
        assertThat(rowsOf(poison)).isZero();
        assertThat(clickCount()).isEqualTo(2);

        List<String> dead = drainDeadLetter(values -> values.stream().anyMatch(v -> v.contains(poison)),
            Duration.ofSeconds(20));
        assertThat(dead).anyMatch(value -> value.contains(poison));
        assertThat(dead).noneMatch(value -> value.contains(first) || value.contains(second));
    }

    @Test
    void theConsumerGroupAdvancesPastEveryRecord() {
        String eventId = UUID.randomUUID().toString();
        produce(event(eventId, urlId));
        Awaitility.await().atMost(30, TimeUnit.SECONDS)
            .untilAsserted(() -> assertThat(rowsOf(eventId)).isEqualTo(1));

        // The committed offset of the group must have moved: the batch was acknowledged after the commit.
        Map<String, Object> offsets = consumerGroupOffsets();
        assertThat(offsets.get("group")).isEqualTo(GROUP);
        assertThat(((Number) offsets.get("committed")).longValue())
            .as("the group must have committed the offset of the stored event")
            .isPositive();
        assertThat(((Number) offsets.get("lag")).longValue())
            .as("the group must not lag behind the log")
            .isZero();
    }

    /**
     * Reads the committed offset and the end of the log from the broker, with a plain consumer that
     * assigns the partitions explicitly (no group membership, no assignment race).
     */
    private Map<String, Object> consumerGroupOffsets() {
        Properties properties = new Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, GROUP);
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");

        Map<String, Object> result = new HashMap<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            List<TopicPartition> partitions = consumer.partitionsFor(TOPIC).stream()
                .map(info -> new TopicPartition(info.topic(), info.partition()))
                .toList();
            consumer.assign(partitions);

            Map<TopicPartition, Long> endOffsets = consumer.endOffsets(partitions);
            Map<TopicPartition, org.apache.kafka.clients.consumer.OffsetAndMetadata> committed =
                consumer.committed(new HashSet<>(partitions));

            long end = endOffsets.values().stream().mapToLong(Long::longValue).sum();
            long committedOffset = committed.values().stream()
                .filter(java.util.Objects::nonNull)
                .mapToLong(org.apache.kafka.clients.consumer.OffsetAndMetadata::offset)
                .sum();

            result.put("committed", committedOffset);
            result.put("logEnd", end);
            result.put("lag", Math.max(0, end - committedOffset));
            result.put("group", GROUP);
        }
        return result;
    }
}
