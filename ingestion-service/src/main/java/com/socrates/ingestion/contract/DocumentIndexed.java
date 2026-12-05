package com.socrates.ingestion.contract;

import java.time.Instant;
import java.util.UUID;

/**
 * Outbound contract, topic {@code lms.rag.document.indexed}: the outcome of one ingestion request.
 * Keyed by courseId like the request, so outcomes for a course arrive in request order.
 *
 * @param requestEventId eventId of the {@link DocumentIngestionRequested} this answers
 * @param occurredAt     when ingestion finished, ISO-8601 UTC
 * @param status         {@code INDEXED} or {@code FAILED}
 * @param embeddingModel and vectorSize let the reader check it embeds queries the same way
 */
public record DocumentIndexed(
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
    public static final int VERSION = 1;

    public enum Status { INDEXED, FAILED }
}
