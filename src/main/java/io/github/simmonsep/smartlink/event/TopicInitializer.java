package io.github.simmonsep.smartlink.event;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Creates the event and dead letter topics on startup.
 *
 * <p>The broker runs with {@code auto.create.topics.enable=false}, so a missing topic would silently turn
 * every publish into a delivery to a non-existent partition and the consumer would spin on
 * {@code UNKNOWN_TOPIC_OR_PARTITION}. Creation is idempotent and failure is non-fatal: the application must
 * still start when the broker is briefly unavailable, and the consumer re-reads metadata once the topic
 * exists.</p>
 */
@Component
public class TopicInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TopicInitializer.class);
    private static final long TIMEOUT_SECONDS = 5;

    private final AdminClient adminClient;
    private final String topic;
    private final int partitions;

    public TopicInitializer(
        AdminClient adminClient,
        @Value("${app.event.topic}") String topic,
        @Value("${app.event.topic-partitions:3}") int partitions
    ) {
        this.adminClient = adminClient;
        this.topic = topic;
        this.partitions = partitions;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensure(topic, partitions);
        ensure(topic + ".DLT", 1);
    }

    private void ensure(String name, int partitionCount) {
        try {
            Set<String> existing = adminClient.listTopics().names().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (existing.contains(name)) {
                return;
            }
            adminClient.createTopics(List.of(new NewTopic(name, partitionCount, (short) 1)))
                .all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            log.info("created kafka topic {} with {} partition(s)", name, partitionCount);
        } catch (Exception ex) {
            log.warn("could not ensure kafka topic {}: {}", name, ex.getMessage());
        }
    }
}
