package io.github.simmonsep.smartlink.stats;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Reads consumer group lag so that a statistics response can state whether it is complete.
 *
 * <p>When Kafka is unreachable the answer is explicitly "unknown" (never a fake zero) and the value is
 * cached for {@code app.stats.backlog-refresh} so that a statistics request never waits on the broker.</p>
 */
@Component
public class BacklogProbe {

    private static final Logger log = LoggerFactory.getLogger(BacklogProbe.class);
    private static final long TIMEOUT_SECONDS = 3;

    private final AdminClient adminClient;
    private final String topic;
    private final String groupId;
    private final Duration refreshInterval;

    private volatile TrafficWindow.IntegrityHint cached =
        TrafficWindow.IntegrityHint.unknown("backlog not probed yet");
    private volatile long lastRefreshMillis;

    public BacklogProbe(
        AdminClient adminClient,
        @Value("${app.event.topic}") String topic,
        @Value("${spring.kafka.consumer.group-id}") String groupId,
        @Value("${app.stats.backlog-refresh}") Duration refreshInterval
    ) {
        this.adminClient = adminClient;
        this.topic = topic;
        this.groupId = groupId;
        this.refreshInterval = refreshInterval;
    }

    public TrafficWindow.IntegrityHint current() {
        long now = System.currentTimeMillis();
        if (now - lastRefreshMillis < refreshInterval.toMillis()) {
            return cached;
        }
        lastRefreshMillis = now;
        try {
            cached = TrafficWindow.IntegrityHint.of(computeLag());
        } catch (Exception ex) {
            cached = TrafficWindow.IntegrityHint.unknown("backlog unknown: " + ex.getClass().getSimpleName());
            log.debug("backlog probe failed: {}", ex.getMessage());
        }
        return cached;
    }

    private long computeLag() throws Exception {
        Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
        adminClient.describeTopics(List.of(topic)).allTopicNames()
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .get(topic).partitions()
            .forEach(info -> latest.put(new TopicPartition(topic, info.partition()), OffsetSpec.latest()));

        Map<TopicPartition, OffsetAndMetadata> committed = adminClient
            .listConsumerGroupOffsets(groupId)
            .partitionsToOffsetAndMetadata()
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> endOffsets =
            adminClient.listOffsets(latest).all().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        long lag = 0;
        for (Map.Entry<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> entry : endOffsets.entrySet()) {
            long end = entry.getValue().offset();
            long consumed = Optional.ofNullable(committed.get(entry.getKey()))
                .map(OffsetAndMetadata::offset)
                .orElse(end);
            lag += Math.max(0, end - consumed);
        }
        return lag;
    }
}
