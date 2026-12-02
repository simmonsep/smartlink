package io.github.simmonsep.smartlink.event;

import io.github.simmonsep.smartlink.observability.LinkMetrics;
import io.micrometer.context.ContextSnapshot;
import tools.jackson.databind.json.JsonMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

/**
 * Bounded in-process queue in front of Kafka.
 *
 * <p>The redirect path only enqueues; it never waits for a broker acknowledgement. When the queue is
 * full the event is dropped and counted, so a broker slowdown degrades analytics instead of redirect
 * latency. A process exit before the broker acknowledges the batch can lose events — that boundary is
 * documented and must be stated in the demo.</p>
 */
@Component
public class QueueingAccessEventPublisher implements AccessEventPublisher, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(QueueingAccessEventPublisher.class);
    private static final int POLL_TIMEOUT_MS = 200;

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final JsonMapper jsonMapper;
    private final LinkMetrics metrics;
    private final String topic;
    private final int sendBatchSize;

    private final BlockingQueue<QueuedEvent> queue;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread sender;

    public QueueingAccessEventPublisher(
        KafkaTemplate<String, String> kafkaTemplate,
        JsonMapper jsonMapper,
        LinkMetrics metrics,
        @Value("${app.event.topic}") String topic,
        @Value("${app.event.queue-capacity}") int queueCapacity,
        @Value("${app.event.send-batch-size}") int sendBatchSize
    ) {
        this.kafkaTemplate = kafkaTemplate;
        this.jsonMapper = jsonMapper;
        this.metrics = metrics;
        this.topic = topic;
        this.sendBatchSize = sendBatchSize;
        this.queue = new ArrayBlockingQueue<>(queueCapacity);
    }

    @Override
    public void publish(AccessEvent event) {
        // The sender runs on its own thread, so the trace context of the redirect has to travel with the
        // event; otherwise the producer span starts a new, unrelated trace.
        if (!queue.offer(new QueuedEvent(event, ContextSnapshot.captureAll()))) {
            metrics.eventProduced("dropped", 1);
            log.warn("access event queue full ({}), event {} dropped for urlId {}",
                queue.size(), event.eventId(), event.urlId());
            return;
        }
        startIfNeeded();
    }

    @Override
    public int queued() {
        return queue.size();
    }

    private void startIfNeeded() {
        if (running.compareAndSet(false, true)) {
            sender = new Thread(this::drainLoop, "access-event-sender");
            sender.setDaemon(true);
            sender.start();
        }
    }

    private void drainLoop() {
        List<QueuedEvent> batch = new ArrayList<>(sendBatchSize);
        while (!Thread.currentThread().isInterrupted()) {
            try {
                QueuedEvent first = queue.poll(POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                queue.drainTo(batch, sendBatchSize - 1);
                sendBatch(batch);
                batch.clear();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                log.error("access event sender loop error", ex);
                batch.clear();
            }
        }
    }

    private void sendBatch(List<QueuedEvent> batch) {
        for (QueuedEvent queued : batch) {
            queued.snapshot().wrap(() -> sendOne(queued.event())).run();
        }
    }

    private void sendOne(AccessEvent event) {
        String payload;
        try {
            payload = jsonMapper.writeValueAsString(event);
        } catch (RuntimeException ex) {
            metrics.eventProduced("failed", 1);
            log.error("could not serialise access event {}", event.eventId(), ex);
            return;
        }
        try {
            CompletableFuture<SendResult<String, String>> future =
                kafkaTemplate.send(topic, String.valueOf(event.urlId()), payload);
            future.whenComplete((result, error) -> {
                if (error != null) {
                    metrics.eventProduced("failed", 1);
                    log.warn("kafka send failed for event {}: {}", event.eventId(), error.getMessage());
                } else {
                    metrics.eventProduced("published", 1);
                }
            });
        } catch (RuntimeException ex) {
            metrics.eventProduced("failed", 1);
            log.warn("kafka send rejected for event {}: {}", event.eventId(), ex.getMessage());
        }
    }

    private record QueuedEvent(AccessEvent event, ContextSnapshot snapshot) {
    }

    @Override
    public void close() {
        running.set(false);
        if (sender != null) {
            sender.interrupt();
        }
    }
}
