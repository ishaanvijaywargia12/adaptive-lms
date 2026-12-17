package com.socrates.ingestion.contract;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Inbound contract, topic {@code lms.rag.document.ingestion.requested}, published by the backend
 * when a PDF lesson is uploaded. Duplicated (not shared) on purpose; see docs/ingestion-service.md.
 * The golden copy of the JSON lives in contracts/ and both services test against it.
 *
 * @param schemaVersion absent on events sent before versioning existed, which are version 1
 */
public record DocumentIngestionRequested(
        Integer schemaVersion,
        String eventId,
        String tenantId,
        LocalDateTime occurredAt,
        UUID courseId,
        String minioKey,
        String originalFilename
) {
    public static final int SUPPORTED_VERSION = 1;

    public int version() {
        return schemaVersion == null ? 1 : schemaVersion;
    }
}
