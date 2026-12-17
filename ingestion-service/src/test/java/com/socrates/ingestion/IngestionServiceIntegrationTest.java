package com.socrates.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.socrates.ingestion.pipeline.ChunkVectorStore;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.qdrant.QdrantContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The service against real Kafka, Qdrant and MinIO: request in, vectors written, outcome out.
 * Requests are sent the way the backend sends them, including its Java type header.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ingestion.retry.max-attempts=2",
        "ingestion.retry.initial-interval-ms=200"
})
class IngestionServiceIntegrationTest {

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.5.0")).withKraft();
    static final QdrantContainer QDRANT = new QdrantContainer("qdrant/qdrant:v1.9.1");
    static final MinIOContainer MINIO = new MinIOContainer(
            DockerImageName.parse("cgr.dev/chainguard/minio:latest").asCompatibleSubstituteFor("minio/minio"));

    static final String BUCKET = "lms-content";
    static final String REQUESTED = "lms.rag.document.ingestion.requested";
    static final String INDEXED = "lms.rag.document.indexed";
    static final String DLQ = "lms.rag.document.ingestion.dlq";

    static KafkaProducer<String, String> producer;
    static KafkaConsumer<String, String> outcomes;
    static final List<ConsumerRecord<String, String>> received = Collections.synchronizedList(new ArrayList<>());
    static MinioClient minio;

    final ObjectMapper json = new ObjectMapper();

    @Autowired ChunkVectorStore vectors;
    @Autowired TestRestTemplate http;

    static {
        KAFKA.start();
        QDRANT.start();
        MINIO.start();
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("ingestion.qdrant.host", QDRANT::getHost);
        registry.add("ingestion.qdrant.port", () -> QDRANT.getMappedPort(6334));
        registry.add("ingestion.minio.url", MINIO::getS3URL);
        registry.add("ingestion.minio.access-key", MINIO::getUserName);
        registry.add("ingestion.minio.secret-key", MINIO::getPassword);
    }

    @BeforeAll
    static void clients() throws Exception {
        minio = MinioClient.builder().endpoint(MINIO.getS3URL()).credentials(MINIO.getUserName(), MINIO.getPassword()).build();
        minio.makeBucket(MakeBucketArgs.builder().bucket(BUCKET).build());

        producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        outcomes = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-observer",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
        outcomes.subscribe(List.of(INDEXED, DLQ));
    }

    @AfterAll
    static void close() {
        producer.close();
        outcomes.close();
    }

    // ─── Tests ───────────────────────────────────────────────────────────────

    @Test
    void readinessIncludesQdrant() {
        String body = http.getForObject("/actuator/health/readiness", String.class);
        assertThat(body).contains("\"status\":\"UP\"").contains("qdrant");
    }

    @Test
    void indexesAnUploadedPdfAndReportsItAndReIndexingIsIdempotent() throws Exception {
        UUID course = UUID.randomUUID();
        String key = "courses/" + course + "/lessons/1/photosynthesis.pdf";
        upload(key, pdf(40, "Chlorophyll absorbs red and blue light; the Calvin cycle fixes carbon dioxide."));

        String first = send("acme", course, key);
        JsonNode indexed = awaitOutcome(INDEXED, first);
        assertThat(indexed.get("status").asText()).isEqualTo("INDEXED");
        int chunks = indexed.get("chunkCount").asInt();
        assertThat(chunks).isGreaterThan(1);
        assertThat(vectors.countChunks("acme", course, key)).isEqualTo(chunks);
        assertThat(vectors.countChunks("demo", course, key)).isZero();

        // Same field names and JSON types as the golden contract the backend reads
        JsonNode contract = json.readTree(Path.of("..", "contracts", "rag-document-indexed.v1.json").toFile());
        assertThat(fieldTypes(indexed)).isEqualTo(fieldTypes(contract));

        // Kafka delivers at least once: a duplicate leaves the same points, not twice as many
        String duplicate = send("acme", course, key);
        assertThat(awaitOutcome(INDEXED, duplicate).get("chunkCount").asInt()).isEqualTo(chunks);
        assertThat(vectors.countChunks("acme", course, key)).isEqualTo(chunks);
    }

    @Test
    void reIndexingAShorterFileRemovesTheChunksItNoLongerHas() throws Exception {
        UUID course = UUID.randomUUID();
        String key = "courses/" + course + "/lessons/2/notes.pdf";
        upload(key, pdf(40, "Mitochondria produce ATP through oxidative phosphorylation in the inner membrane."));
        int before = awaitOutcome(INDEXED, send("acme", course, key)).get("chunkCount").asInt();

        upload(key, pdf(4, "Mitochondria produce ATP."));
        int after = awaitOutcome(INDEXED, send("acme", course, key)).get("chunkCount").asInt();

        assertThat(after).isLessThan(before);
        assertThat(vectors.countChunks("acme", course, key)).isEqualTo(after);
    }

    @Test
    void aMissingDocumentIsReportedFailedAndDeadLetteredWithoutRetrying() throws Exception {
        UUID course = UUID.randomUUID();
        String key = "courses/" + course + "/lessons/3/never-uploaded.pdf";
        String eventId = send("acme", course, key);

        JsonNode failed = awaitOutcome(INDEXED, eventId);
        assertThat(failed.get("status").asText()).isEqualTo("FAILED");
        assertThat(failed.get("errorMessage").asText()).contains("Object not found");

        ConsumerRecord<String, String> dead = awaitRecord(DLQ, r -> r.value().contains(eventId));
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).endsWith("UnprocessableDocumentException");
        assertThat(header(dead, "kafka_dlt-original-topic")).isEqualTo(REQUESTED);
    }

    @Test
    void aMalformedMessageIsDeadLetteredAsItsOriginalBytesAndDoesNotBlockThePartition() throws Exception {
        String garbage = "not json " + UUID.randomUUID();
        producer.send(new ProducerRecord<>(REQUESTED, "same-key", garbage)).get();

        ConsumerRecord<String, String> dead = awaitRecord(DLQ, r -> r.value().equals(garbage));
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).endsWith("DeserializationException");

        // The next message on the partition is still processed
        UUID course = UUID.randomUUID();
        String key = "courses/" + course + "/lessons/4/after-garbage.pdf";
        upload(key, pdf(2, "Still processed."));
        assertThat(awaitOutcome(INDEXED, send("acme", course, key)).get("status").asText()).isEqualTo("INDEXED");
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    /** Sends a request exactly as the backend does, including its Java type header. */
    private String send(String tenant, UUID course, String key) throws Exception {
        String eventId = UUID.randomUUID().toString();
        String body = """
                {"eventId":"%s","tenantId":"%s","occurredAt":[2026,12,5,10,15,30,123000000],"schemaVersion":1,
                 "courseId":"%s","minioKey":"%s","originalFilename":"%s"}
                """.formatted(eventId, tenant, course, key, Path.of(key).getFileName());
        ProducerRecord<String, String> record = new ProducerRecord<>(REQUESTED, course.toString(), body);
        record.headers().add("__TypeId__", "com.lms.kafka.event.RagDocumentIngestionEvent".getBytes(StandardCharsets.UTF_8));
        producer.send(record).get();
        return eventId;
    }

    private JsonNode awaitOutcome(String topic, String requestEventId) throws Exception {
        return json.readTree(awaitRecord(topic, r -> r.value().contains("\"requestEventId\":\"" + requestEventId + "\"")).value());
    }

    private static ConsumerRecord<String, String> awaitRecord(String topic,
                                                              java.util.function.Predicate<ConsumerRecord<String, String>> match) {
        return await().atMost(Duration.ofSeconds(90)).until(() -> {
            synchronized (outcomes) {
                outcomes.poll(Duration.ofMillis(200)).forEach(received::add);
            }
            return received.stream().filter(r -> r.topic().equals(topic) && match.test(r)).findFirst();
        }, Optional::isPresent).orElseThrow();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> fieldTypes(JsonNode node) {
        Map<String, String> types = new TreeMap<>();
        node.fields().forEachRemaining(f -> types.put(f.getKey(), f.getValue().isNull() ? "nullable" : f.getValue().getNodeType().name()));
        // errorMessage is null on success; compare presence, not the null-vs-string type
        types.computeIfPresent("errorMessage", (k, v) -> "nullable");
        return types;
    }

    private static void upload(String key, byte[] bytes) throws Exception {
        minio.putObject(PutObjectArgs.builder().bucket(BUCKET).object(key)
                .stream(new ByteArrayInputStream(bytes), bytes.length, -1)
                .contentType("application/pdf").build());
    }

    /** A real PDF of {@code pages} pages, each repeating the sentence with a page number. */
    private static byte[] pdf(int pages, String sentence) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int p = 1; p <= pages; p++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream text = new PDPageContentStream(doc, page)) {
                    text.beginText();
                    text.setFont(PDType1Font.HELVETICA, 10);
                    text.newLineAtOffset(40, 740);
                    for (int line = 0; line < 8; line++) {
                        text.showText("Page " + p + ", line " + line + ": " + sentence);
                        text.newLineAtOffset(0, -14);
                    }
                    text.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }
}
