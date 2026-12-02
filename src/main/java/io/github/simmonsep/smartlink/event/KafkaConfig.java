package io.github.simmonsep.smartlink.event;

import io.micrometer.observation.ObservationRegistry;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Kafka wiring.
 *
 * <p>Producer and consumer factories are declared explicitly as {@code String} typed beans: the Boot
 * auto-configuration exposes {@code KafkaTemplate<?, ?>}, which does not satisfy an injection point of
 * {@code KafkaTemplate<String, String>}.</p>
 *
 * <p>Error strategy: the consumer commits only after the batch transaction committed
 * ({@code MANUAL_IMMEDIATE}). Infrastructure failures are retried with a fixed backoff and the offset is
 * never advanced, which effectively pauses the partition while keeping a recoverable position. Malformed
 * records are moved to the dead letter topic inside the listener; the recoverer is a safety net for
 * anything escaping that path.</p>
 */
@Configuration
@EnableKafka
public class KafkaConfig {

    @Bean
    public ProducerFactory<String, String> accessEventProducerFactory(
        @Value("${spring.kafka.bootstrap-servers}") String bootstrapServers
    ) {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.RETRIES_CONFIG, 5);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 2000);
        // delivery.timeout.ms must be >= linger.ms + request.timeout.ms, otherwise the producer cannot even
        // be constructed ("Failed to construct kafka producer").
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 10000);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<String, String> accessEventKafkaTemplate(
        ProducerFactory<String, String> accessEventProducerFactory,
        ObservationRegistry observationRegistry
    ) {
        KafkaTemplate<String, String> template = new KafkaTemplate<>(accessEventProducerFactory);
        // Producer/consumer observations are what carry the trace context across the broker: without them
        // the redirect trace and the statistics write are two unrelated traces.
        template.setObservationRegistry(observationRegistry);
        template.setObservationEnabled(true);
        return template;
    }

    @Bean
    public ConsumerFactory<String, String> accessEventConsumerFactory(
        @Value("${spring.kafka.bootstrap-servers}") String bootstrapServers,
        @Value("${spring.kafka.consumer.group-id}") String groupId
    ) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 500);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public NewTopic accessEventTopic(@Value("${app.event.topic}") String topic) {
        return TopicBuilder.name(topic).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic accessEventDeadLetterTopic(@Value("${app.event.topic}") String topic) {
        return TopicBuilder.name(topic + ".DLT").partitions(1).replicas(1).build();
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> accessEventListenerFactory(
        ConsumerFactory<String, String> accessEventConsumerFactory,
        KafkaTemplate<String, String> accessEventKafkaTemplate,
        ObservationRegistry observationRegistry,
        @Value("${app.event.topic}") String topic,
        @Value("${app.event.consumer-auto-startup:true}") boolean consumerAutoStartup
    ) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(accessEventKafkaTemplate,
            (record, ex) -> new TopicPartition(topic + ".DLT", -1));

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer,
            new FixedBackOff(1000L, Long.MAX_VALUE));
        // Permanent failures must not be retried forever: a message that violates a constraint (for
        // example a url id that no longer exists) would otherwise block its partition for good, because the
        // offset never advances. These are routed to the dead letter topic instead.
        errorHandler.addNotRetryableExceptions(
            IllegalArgumentException.class,
            org.springframework.dao.DataIntegrityViolationException.class,
            org.springframework.dao.InvalidDataAccessApiUsageException.class
        );

        ConcurrentKafkaListenerContainerFactory<String, String> factory =
            new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(accessEventConsumerFactory);
        factory.setBatchListener(true);
        factory.setConcurrency(2);
        factory.setAutoStartup(consumerAutoStartup);
        factory.setCommonErrorHandler(errorHandler);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.getContainerProperties().setObservationEnabled(true);
        factory.getContainerProperties().setObservationRegistry(observationRegistry);
        return factory;
    }
}
