package com.socrates.ingestion.messaging;

import com.socrates.ingestion.config.ClientConfig;
import com.socrates.ingestion.config.IngestionProperties;
import com.socrates.ingestion.contract.DocumentIndexed;
import com.socrates.ingestion.contract.DocumentIngestionRequested;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Tells the backend how an ingestion request ended, keyed by courseId like the request. */
@Component
public class IndexedEventPublisher {

    private final KafkaTemplate<String, Object> kafka;
    private final String topic;
    private final int vectorSize;

    public IndexedEventPublisher(KafkaTemplate<String, Object> kafka, IngestionProperties props) {
        this.kafka = kafka;
        this.topic = props.topics().indexed();
        this.vectorSize = props.qdrant().vectorSize();
    }

    public void indexed(DocumentIngestionRequested request, int chunkCount, long fileSizeBytes) {
        send(request, DocumentIndexed.Status.INDEXED, chunkCount, fileSizeBytes, null);
    }

    public void failed(DocumentIngestionRequested request, String reason) {
        send(request, DocumentIndexed.Status.FAILED, 0, null, reason);
    }

    /**
     * Waits for the broker's ack: if this send fails, the listener throws and the whole request is
     * retried. That is safe because re-indexing is idempotent, and it means the request's offset is
     * never committed while the backend still has not been told the outcome.
     */
    private void send(DocumentIngestionRequested request, DocumentIndexed.Status status,
                      int chunkCount, Long fileSizeBytes, String error) {
        DocumentIndexed event = new DocumentIndexed(
                DocumentIndexed.VERSION,
                UUID.randomUUID().toString(),
                request.eventId(),
                request.tenantId(),
                Instant.now(),
                request.courseId(),
                request.minioKey(),
                status,
                chunkCount,
                fileSizeBytes,
                ClientConfig.EMBEDDING_MODEL_NAME,
                vectorSize,
                error);
        try {
            kafka.send(topic, request.courseId().toString(), event).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Could not publish " + status + " for request " + request.eventId(), e);
        }
    }
}
