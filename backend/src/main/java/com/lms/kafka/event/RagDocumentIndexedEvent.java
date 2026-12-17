package com.lms.kafka.event;

import java.time.Instant;
import java.util.UUID;

/**
 * Published by the ingestion-service when it finishes (or gives up on) one
 * {@link RagDocumentIngestionEvent}.
 *
 * <p><b>Topic:</b> {@code lms.rag.document.indexed}, keyed by courseId.
 * <p><b>Contract:</b> {@code contracts/rag-document-indexed.v1.json}. The ingestion-service
 * owns this schema; this is the backend's copy of it.
 *
 * @param requestEventId eventId of the ingestion request this answers
 * @param occurredAt     when ingestion finished, ISO-8601 UTC
 * @param status         INDEXED or FAILED
 */
public record RagDocumentIndexedEvent(
        int schemaVersion,
        String eventId,
        String requestEventId,
        String tenantId,
        Instant occurredAt,
        UUID courseId,
        String minioKey,
        Status status,
        int chunkCount,
        Long fileSizeBytes,
        String embeddingModel,
        int vectorSize,
        String errorMessage
) {
    public enum Status { INDEXED, FAILED }
}
