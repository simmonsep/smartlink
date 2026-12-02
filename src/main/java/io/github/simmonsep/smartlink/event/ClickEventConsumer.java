package io.github.simmonsep.smartlink.event;

import io.github.simmonsep.smartlink.observability.LinkMetrics;
import tools.jackson.databind.json.JsonMapper;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Batch consumer that turns access events into {@code click_events} rows.
 *
 * <p>Idempotency is delegated to the database: {@code event_id} is unique and the insert uses
 * {@code ON CONFLICT DO NOTHING}, so a redelivery after a crash between "commit" and "acknowledge"
 * cannot double count. {@code urls.click_count} is incremented by the number of rows this batch
 * actually inserted, in the same transaction, which keeps the legacy interface field consistent with
 * the event table.</p>
 *
 * <p>The offset is acknowledged only after the transaction committed. A database failure propagates:
 * the batch is retried with a backoff and the consumer position stays recoverable. Malformed records
 * are moved to the dead letter topic before the offset advances.</p>
 */
@Component
public class ClickEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(ClickEventConsumer.class);

    /** A broker record together with the event it carries. */
    private record RecordEvent(ConsumerRecord<String, String> record, AccessEvent event) {
    }

    private static final String INSERT_SQL = """
        INSERT INTO click_events (event_id, url_id, clicked_at, referrer, user_agent, ip_hash)
        VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT (event_id) DO NOTHING
        """;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final JsonMapper jsonMapper;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectProvider<Propagator> propagatorProvider;
    private final ObjectProvider<Tracer> tracerProvider;
    private final LinkMetrics metrics;
    private final boolean holdAfterCommit;
    private final String deadLetterTopic;

    public ClickEventConsumer(
        JdbcTemplate jdbcTemplate,
        TransactionTemplate transactionTemplate,
        JsonMapper jsonMapper,
        KafkaTemplate<String, String> kafkaTemplate,
        ObjectProvider<Propagator> propagatorProvider,
        ObjectProvider<Tracer> tracerProvider,
        LinkMetrics metrics,
        @Value("${app.event.topic}") String topic,
        @Value("${app.event.hold-after-commit:false}") boolean holdAfterCommit
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.jsonMapper = jsonMapper;
        this.kafkaTemplate = kafkaTemplate;
        this.propagatorProvider = propagatorProvider;
        this.tracerProvider = tracerProvider;
        this.metrics = metrics;
        this.holdAfterCommit = holdAfterCommit;
        this.deadLetterTopic = topic + ".DLT";
    }

    @KafkaListener(topics = "${app.event.topic}", containerFactory = "accessEventListenerFactory")
    public void onBatch(List<ConsumerRecord<String, String>> records, Acknowledgment acknowledgment) {
        if (records == null || records.isEmpty()) {
            acknowledgment.acknowledge();
            return;
        }

        // The record is kept next to its event: a record that has to be diverted to the dead letter
        // topic must carry its original topic, partition and offset.
        List<RecordEvent> pairs = new ArrayList<>(records.size());
        for (ConsumerRecord<String, String> record : records) {
            AccessEvent event = parse(record);
            if (event != null) {
                pairs.add(new RecordEvent(record, event));
            }
        }

        if (!pairs.isEmpty()) {
            // Commit first, acknowledge after: a failure here must leave the offset untouched.
            persistWithTrace(pairs);
        }

        // Diagnostic hook for the A04 redelivery experiment: block exactly between commit and ack, so the
        // process can be killed at that point and a real broker redelivers the batch. Never enable in
        // production; the listener thread parks until interrupted.
        if (holdAfterCommit) {
            log.warn("holding after commit before ack (app.event.hold-after-commit=true)");
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    TimeUnit.SECONDS.sleep(1);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        acknowledgment.acknowledge();
    }

    /**
     * Batch listeners do not get a consumer span from Spring Kafka, so the trace context is extracted from
     * the record headers here and attached to the persistence step. The producer span of the redirect and
     * this span then share one trace, which is what makes "click -> stored row" traceable end to end.
     */
    private void persistWithTrace(List<RecordEvent> pairs) {
        ConsumerRecord<String, String> first = pairs.get(0).record();
        List<AccessEvent> events = pairs.stream().map(RecordEvent::event).toList();
        Propagator propagator = propagatorProvider.getIfAvailable();
        Tracer tracer = tracerProvider.getIfAvailable();
        if (propagator == null || tracer == null) {
            transactionTemplate.executeWithoutResult(status -> persist(events));
            return;
        }

        Map<String, String> headers = new HashMap<>();
        first.headers().forEach(header -> {
            if (header.value() != null) {
                headers.put(header.key(), new String(header.value(), StandardCharsets.UTF_8));
            }
        });

        Span span = propagator.extract(headers, Map::get)
            .name("event.batch.persist")
            .kind(Span.Kind.CONSUMER)
            .start();
        try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
            persistIsolatingFailures(pairs);
        } finally {
            span.end();
        }
    }

    /**
     * Stores the batch, and isolates the records that can never be stored.
     *
     * <p>A constraint violation (for example an event pointing at a link that no longer exists) is
     * permanent: retrying the whole batch forever would block the partition, while failing the batch
     * would send the valid records to the dead letter topic as well. So the batch is stored in one
     * transaction first, and only if that fails are the records retried one by one, each in its own
     * transaction. The offending record alone is diverted to the dead letter topic; the valid records
     * of the same batch are stored and counted as usual.</p>
     */
    private void persistIsolatingFailures(List<RecordEvent> pairs) {
        List<AccessEvent> events = pairs.stream().map(RecordEvent::event).toList();
        try {
            transactionTemplate.executeWithoutResult(status -> persist(events));
            return;
        } catch (DataIntegrityViolationException ex) {
            log.warn("batch contains at least one record that violates a constraint, isolating records: {}",
                ex.getMessage());
        }

        for (RecordEvent pair : pairs) {
            try {
                transactionTemplate.executeWithoutResult(status -> persist(List.of(pair.event())));
            } catch (DataIntegrityViolationException inner) {
                moveToDeadLetter(pair.record(), inner);
                metrics.eventsConsumed("dead_letter", 1);
            }
        }
    }

    private void persist(List<AccessEvent> events) {
        List<Object[]> arguments = new ArrayList<>(events.size());
        for (AccessEvent event : events) {
            arguments.add(new Object[]{
                event.eventId(),
                event.urlId(),
                Timestamp.from(event.occurredAt()),
                event.referrer(),
                event.userAgent(),
                event.ipHash()
            });
        }

        int[] affected = jdbcTemplate.batchUpdate(INSERT_SQL, arguments);

        Map<Long, Long> insertedPerUrl = new HashMap<>();
        int inserted = 0;
        for (int i = 0; i < affected.length; i++) {
            if (affected[i] > 0) {
                inserted++;
                insertedPerUrl.merge(events.get(i).urlId(), 1L, Long::sum);
            }
        }

        insertedPerUrl.forEach((urlId, delta) ->
            jdbcTemplate.update("UPDATE urls SET click_count = click_count + ? WHERE id = ?", delta, urlId));

        metrics.eventsConsumed("stored", inserted);
        int duplicates = events.size() - inserted;
        if (duplicates > 0) {
            metrics.eventsConsumed("duplicate", duplicates);
        }
        log.debug("persisted {} of {} events", inserted, events.size());
    }

    private AccessEvent parse(ConsumerRecord<String, String> record) {
        try {
            AccessEvent event = jsonMapper.readValue(record.value(), AccessEvent.class);
            if (event.eventId() == null || event.urlId() == null || event.occurredAt() == null) {
                throw new IllegalArgumentException("incomplete access event");
            }
            return event;
        } catch (Exception ex) {
            log.warn("bad access event at {}-{}@{}: {}", record.topic(), record.partition(),
                record.offset(), ex.getMessage());
            moveToDeadLetter(record, ex);
            metrics.eventsConsumed("dead_letter", 1);
            return null;
        }
    }

    private void moveToDeadLetter(ConsumerRecord<String, String> record, Exception cause) {
        try {
            kafkaTemplate.send(deadLetterTopic, record.key(), record.value()).get(5, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("could not move bad record to dead letter topic", ex);
        }
        log.info("moved bad record {}@{} to {} ({})", record.partition(), record.offset(),
            deadLetterTopic, cause.getClass().getSimpleName());
    }

    static UUID parseEventId(String value) {
        return UUID.fromString(value);
    }
}
