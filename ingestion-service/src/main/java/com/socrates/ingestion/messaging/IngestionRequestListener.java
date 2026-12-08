package com.socrates.ingestion.messaging;

import com.socrates.ingestion.contract.DocumentIngestionRequested;
import com.socrates.ingestion.pipeline.IngestionPipeline;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Entry point: one upload event in, one {@code DocumentIndexed} event out.
 * Exceptions are not caught here; {@link KafkaErrorHandlingConfig} decides between retry and
 * dead-letter, and reports FAILED to the backend once it gives up.
 */
@Component
@Slf4j
public class IngestionRequestListener {

    private final IngestionPipeline pipeline;
    private final IndexedEventPublisher publisher;

    public IngestionRequestListener(IngestionPipeline pipeline, IndexedEventPublisher publisher) {
        this.pipeline = pipeline;
        this.publisher = publisher;
    }

    // Same group id the backend's in-process consumer used, so cutover resumes from its committed offsets
    @KafkaListener(topics = "${ingestion.topics.requested}", groupId = "lms-rag-ingestion-group")
    public void onRequested(DocumentIngestionRequested request) throws Exception {
        MDC.put("tenantId", request.tenantId());
        MDC.put("eventId", request.eventId());
        try {
            if (request.version() > DocumentIngestionRequested.SUPPORTED_VERSION) {
                throw new UnsupportedSchemaVersionException(request.version());
            }
            log.info("[INGEST] START course={} key={}", request.courseId(), request.minioKey());
            long started = System.nanoTime();
            IngestionPipeline.Result result = pipeline.ingest(request);
            publisher.indexed(request, result.chunkCount(), result.fileSizeBytes());
            log.info("[INGEST] DONE in {} ms", (System.nanoTime() - started) / 1_000_000);
        } finally {
            MDC.remove("tenantId");
            MDC.remove("eventId");
        }
    }
}
