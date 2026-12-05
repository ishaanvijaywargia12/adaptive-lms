package com.lms.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lms.kafka.event.RagDocumentIndexedEvent;
import com.lms.kafka.event.RagDocumentIngestionEvent;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The backend's half of the contract with the ingestion-service: it must write the request
 * exactly as in contracts/, and read the indexed event from contracts/. The ingestion-service
 * runs the mirror-image test against the same files.
 */
class IngestionContractTest {

    private static final Path CONTRACTS = Path.of("..", "contracts");
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void backendWritesTheIngestionRequestAsInTheContract() throws Exception {
        RagDocumentIngestionEvent event = RagDocumentIngestionEvent.builder()
                .eventId("6f1c2a9e-0d4b-4c43-9a51-3b7e2f0c8d11")
                .tenantId("demo")
                .occurredAt(LocalDateTime.of(2026, 12, 5, 10, 15, 30, 123_000_000))
                .courseId(UUID.fromString("0b6d4f9a-6a8e-4d1f-9c3e-2f5a7b8c9d01"))
                .minioKey("courses/0b6d4f9a-6a8e-4d1f-9c3e-2f5a7b8c9d01/lessons/42/lecture-1.pdf")
                .originalFilename("lecture-1.pdf")
                .build();

        // The serializer the backend's KafkaTemplate is configured with
        try (JsonSerializer<Object> serializer = new JsonSerializer<>()) {
            JsonNode written = json.readTree(serializer.serialize("t", event));
            JsonNode contract = json.readTree(CONTRACTS.resolve("rag-document-ingestion-requested.v1.json").toFile());
            assertThat(written).isEqualTo(contract);
        }
    }

    @Test
    void backendReadsTheIndexedEventFromTheContract() throws Exception {
        // Configured the way RagDocumentIndexedConsumer's @KafkaListener configures it
        try (JsonDeserializer<Object> deserializer = new JsonDeserializer<>()) {
            deserializer.configure(Map.of(
                    JsonDeserializer.USE_TYPE_INFO_HEADERS, false,
                    JsonDeserializer.VALUE_DEFAULT_TYPE, RagDocumentIndexedEvent.class.getName(),
                    JsonDeserializer.TRUSTED_PACKAGES, "com.lms.kafka.event"), false);

            byte[] contract = Files.readAllBytes(CONTRACTS.resolve("rag-document-indexed.v1.json"));
            RagDocumentIndexedEvent event = (RagDocumentIndexedEvent) deserializer.deserialize("t", contract);

            assertThat(event.schemaVersion()).isEqualTo(1);
            assertThat(event.requestEventId()).isEqualTo("6f1c2a9e-0d4b-4c43-9a51-3b7e2f0c8d11");
            assertThat(event.tenantId()).isEqualTo("demo");
            assertThat(event.occurredAt()).isEqualTo(Instant.parse("2026-12-05T10:16:02.500Z"));
            assertThat(event.courseId()).isEqualTo(UUID.fromString("0b6d4f9a-6a8e-4d1f-9c3e-2f5a7b8c9d01"));
            assertThat(event.status()).isEqualTo(RagDocumentIndexedEvent.Status.INDEXED);
            assertThat(event.chunkCount()).isEqualTo(37);
            assertThat(event.fileSizeBytes()).isEqualTo(482113L);
            assertThat(event.vectorSize()).isEqualTo(384);
        }
    }

    @Test
    void backendToleratesFieldsAddedToTheIndexedEventLater() throws Exception {
        try (JsonDeserializer<Object> deserializer = new JsonDeserializer<>()) {
            deserializer.configure(Map.of(
                    JsonDeserializer.USE_TYPE_INFO_HEADERS, false,
                    JsonDeserializer.VALUE_DEFAULT_TYPE, RagDocumentIndexedEvent.class.getName()), false);
            var node = (com.fasterxml.jackson.databind.node.ObjectNode)
                    json.readTree(CONTRACTS.resolve("rag-document-indexed.v1.json").toFile());
            node.put("pageCount", 12);

            RagDocumentIndexedEvent event = (RagDocumentIndexedEvent) deserializer.deserialize("t", json.writeValueAsBytes(node));
            assertThat(event.chunkCount()).isEqualTo(37);
        }
    }
}
