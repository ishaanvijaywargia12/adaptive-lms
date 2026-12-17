package com.socrates.ingestion.messaging;

import com.socrates.ingestion.config.IngestionProperties;
import com.socrates.ingestion.contract.DocumentIngestionRequested;
import com.socrates.ingestion.pipeline.UnprocessableDocumentException;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Failure policy for ingestion requests:
 * <ul>
 *   <li>Transient errors (MinIO, Qdrant or Kafka unreachable) are retried in place with
 *       exponential backoff. The partition waits, which keeps per-course ordering.</li>
 *   <li>Permanent errors (missing/unreadable/empty document, unknown schema version, a message
 *       that is not valid JSON) skip the retries.</li>
 *   <li>When it gives up, the backend gets a FAILED {@code DocumentIndexed} event and the original
 *       record goes to the dead-letter topic with the exception in its headers, for replay.</li>
 * </ul>
 */
@Configuration
@Slf4j
public class KafkaErrorHandlingConfig {

    @Bean
    public DefaultErrorHandler ingestionErrorHandler(KafkaTemplate<String, Object> jsonTemplate,
                                                     KafkaProperties kafkaProperties,
                                                     IndexedEventPublisher publisher,
                                                     IngestionProperties props) {
        // A record that failed to deserialize is re-sent as its original bytes, everything else as JSON
        Map<Class<?>, KafkaOperations<?, ?>> templates = new LinkedHashMap<>();
        templates.put(byte[].class, bytesTemplate(kafkaProperties));
        templates.put(Object.class, jsonTemplate);
        DeadLetterPublishingRecoverer deadLetter = new DeadLetterPublishingRecoverer(templates,
                (record, ex) -> new TopicPartition(props.topics().deadLetter(), -1));

        ConsumerRecordRecoverer recoverer = (record, ex) -> {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            log.error("[INGEST] Giving up on offset {}-{}@{}: {}",
                    record.topic(), record.partition(), record.offset(), cause.getMessage());
            if (record.value() instanceof DocumentIngestionRequested request) {
                publisher.failed(request, cause.getMessage());
            }
            deadLetter.accept(record, ex);
        };

        IngestionProperties.Retry retry = props.retry();
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(retry.maxAttempts() - 1);
        backOff.setInitialInterval(retry.initialIntervalMs());
        backOff.setMultiplier(retry.multiplier());

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(UnprocessableDocumentException.class,
                UnsupportedSchemaVersionException.class, DeserializationException.class);
        return handler;
    }

    private static KafkaTemplate<String, byte[]> bytesTemplate(KafkaProperties kafkaProperties) {
        Map<String, Object> config = kafkaProperties.buildProducerProperties(null);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(config));
    }

    // Created if missing. In Docker Compose kafka-init creates them first with the same settings.
    @Bean
    public NewTopic requestedTopic(IngestionProperties props) {
        return TopicBuilder.name(props.topics().requested()).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic indexedTopic(IngestionProperties props) {
        return TopicBuilder.name(props.topics().indexed()).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic deadLetterTopic(IngestionProperties props) {
        return TopicBuilder.name(props.topics().deadLetter()).partitions(1).replicas(1).build();
    }
}
