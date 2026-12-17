package com.lms.kafka.event;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.util.UUID;

/**
 * Kafka event published when an instructor uploads a PDF course material.
 * <p>
 * Consumed by the separate ingestion-service, which downloads the PDF from MinIO, extracts,
 * chunks and embeds it into Qdrant, then answers with a {@link RagDocumentIndexedEvent}.
 *
 * <p><b>Topic:</b> {@code lms.rag.document.ingestion.requested}, keyed by courseId.
 * <p><b>Contract:</b> {@code contracts/rag-document-ingestion-requested.v1.json}. The
 * ingestion-service keeps its own copy of this class, so change both and that file together;
 * see docs/ingestion-service.md for the versioning rules.
 */
@Data
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
public class RagDocumentIngestionEvent extends BaseEvent {

    public static final int SCHEMA_VERSION = 1;

    /** Bumped only for a breaking change. Adding an optional field keeps version 1. */
    @Builder.Default
    private int schemaVersion = SCHEMA_VERSION;

    /** ID of the course this material belongs to. Used as Qdrant payload filter. */
    private UUID courseId;

    /**
     * MinIO object key of the uploaded PDF.
     * Example: {@code lms-content/tenant-a/course-uuid/lecture1.pdf}
     */
    private String minioKey;

    /** Original filename from the multipart upload, used for logging. */
    private String originalFilename;
}
