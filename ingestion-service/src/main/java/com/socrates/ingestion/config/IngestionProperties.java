package com.socrates.ingestion.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Everything tunable about the pipeline, bound from the {@code ingestion.*} keys. */
@ConfigurationProperties(prefix = "ingestion")
public record IngestionProperties(
        Topics topics,
        Chunking chunking,
        Qdrant qdrant,
        Minio minio,
        Retry retry
) {
    public record Topics(String requested, String indexed, String deadLetter) {}

    public record Chunking(int size, int overlap, int upsertBatchSize) {}

    public record Qdrant(String host, int port, String apiKey, boolean useTls, String collection, int vectorSize) {}

    public record Minio(String url, String accessKey, String secretKey, String bucket) {}

    /** Exponential backoff for transient failures before a request is dead-lettered. */
    public record Retry(int maxAttempts, long initialIntervalMs, double multiplier) {}
}
