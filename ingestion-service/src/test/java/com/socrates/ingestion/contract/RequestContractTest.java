package com.socrates.ingestion.contract;

import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.serializer.JsonDeserializer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ingestion-service reads the backend's request from contracts/, configured as in
 * application.yml. The backend's IngestionContractTest checks it writes that same JSON.
 * (Writing the indexed event is checked against its contract in IngestionServiceIntegrationTest.)
 */
class RequestContractTest {

    private static final Path CONTRACT = Path.of("..", "contracts", "rag-document-ingestion-requested.v1.json");

    private static JsonDeserializer<Object> configuredLikeTheListener() {
        JsonDeserializer<Object> deserializer = new JsonDeserializer<>();
        deserializer.configure(Map.of(
                JsonDeserializer.USE_TYPE_INFO_HEADERS, false,
                JsonDeserializer.VALUE_DEFAULT_TYPE, DocumentIngestionRequested.class.getName()), false);
        return deserializer;
    }

    @Test
    void readsTheBackendsRequest() throws Exception {
        try (JsonDeserializer<Object> deserializer = configuredLikeTheListener()) {
            var request = (DocumentIngestionRequested) deserializer.deserialize("t", Files.readAllBytes(CONTRACT));

            assertThat(request.version()).isEqualTo(1);
            assertThat(request.eventId()).isEqualTo("6f1c2a9e-0d4b-4c43-9a51-3b7e2f0c8d11");
            assertThat(request.tenantId()).isEqualTo("demo");
            assertThat(request.occurredAt()).isEqualTo(LocalDateTime.of(2026, 12, 5, 10, 15, 30, 123_000_000));
            assertThat(request.courseId()).isEqualTo(UUID.fromString("0b6d4f9a-6a8e-4d1f-9c3e-2f5a7b8c9d01"));
            assertThat(request.minioKey()).endsWith("/lecture-1.pdf");
        }
    }

    @Test
    void aRequestFromBeforeVersioningIsVersionOne() throws Exception {
        String legacy = Files.readString(CONTRACT).replace("\"schemaVersion\": 1,", "");
        try (JsonDeserializer<Object> deserializer = configuredLikeTheListener()) {
            var request = (DocumentIngestionRequested) deserializer.deserialize("t", legacy.getBytes());
            assertThat(request.schemaVersion()).isNull();
            assertThat(request.version()).isEqualTo(1);
        }
    }
}
