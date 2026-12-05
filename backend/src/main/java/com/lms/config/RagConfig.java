package com.lms.config;

import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RAG (Retrieval-Augmented Generation) configuration.
 * <p>
 * Registers:
 * <ul>
 *   <li>{@link EmbeddingModel} — Local AllMiniLmL6V2 (384-dimensional output)</li>
 *   <li>{@link ChatLanguageModel} — Google Gemini, model set by {@code gemini.model}</li>
 *   <li>{@link QdrantClient} — gRPC client used for searches only</li>
 * </ul>
 *
 * <p>Supports both local Qdrant (plain TCP) and Qdrant Cloud (TLS + API key).
 * Set {@code qdrant.use-tls=true} and {@code qdrant.api-key=<key>} for cloud.
 */
@Configuration
@Slf4j
public class RagConfig {

    /** Single shared Qdrant collection. Tenant isolation enforced via payload filters. */
    public static final String QDRANT_COLLECTION = "lms_course_chunks";

    @Value("${gemini.api-key:}")
    private String geminiApiKey;

    @Value("${gemini.model:gemini-3.5-flash-lite}")
    private String geminiModel;

    @Value("${qdrant.host:localhost}")
    private String qdrantHost;

    @Value("${qdrant.port:6334}")
    private int qdrantPort;

    /**
     * For Qdrant Cloud: set to API key from cloud.qdrant.io.
     * Leave empty for local Docker instance.
     */
    @Value("${qdrant.api-key:}")
    private String qdrantApiKey;

    /**
     * Set to {@code true} for Qdrant Cloud (requires TLS).
     * {@code false} for local Docker.
     */
    @Value("${qdrant.use-tls:false}")
    private boolean qdrantUseTls;

    @Value("${qdrant.collection.vector-size:384}")
    private int vectorSize;

    // ─── LangChain4j Beans ────────────────────────────────────────────────────

    /**
     * Local embedding model using AllMiniLmL6V2.
     * Produces 384-dimensional float vectors — matches {@code vector-size: 384} in config.
     */
    @Bean
    public EmbeddingModel embeddingModel() {
        if ("disabled".equalsIgnoreCase(qdrantHost) || qdrantHost == null || qdrantHost.isBlank()) {
            log.warn("[RAG] Qdrant is disabled — skipping AllMiniLmL6V2 local embedding model to save RAM.");
            return textSegments -> dev.langchain4j.model.output.Response.from(
                    textSegments.stream()
                            .map(ts -> dev.langchain4j.data.embedding.Embedding.from(new float[vectorSize]))
                            .toList()
            );
        }
        log.info("[RAG] Loading AllMiniLmL6V2 local embedding model (384 dims)...");
        return new AllMiniLmL6V2EmbeddingModel();
    }

    /**
     * Google Gemini chat model.
     * Without an API key the model throws, so the doubt ends as FAILED with a clear reason.
     * It must not return text: that text would be stored as a RESOLVED answer and cached.
     */
    @Bean
    public ChatLanguageModel chatModel() {
        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            log.warn("[RAG] GEMINI_API_KEY is not set. RAG doubt answering will return an error message.");
            return messages -> {
                throw new IllegalStateException("AI answering is unavailable: GEMINI_API_KEY is not configured.");
            };
        }
        log.info("[RAG] Initializing Gemini chat model {}.", geminiModel);
        return GoogleAiGeminiChatModel.builder()
                .apiKey(geminiApiKey)
                .modelName(geminiModel)
                .temperature(0.2)
                .maxRetries(5) // Free-tier models often return a short-lived 503 under load
                .build();
    }

    // ─── Qdrant Client Bean ───────────────────────────────────────────────────

    /**
     * Qdrant gRPC client.
     * <ul>
     *   <li>Local: plain TCP, no auth</li>
     *   <li>Qdrant Cloud: TLS enabled, API key in metadata</li>
     * </ul>
     * The collection and its payload indexes are created by the ingestion-service, its only writer.
     */
    @Bean
    public QdrantClient qdrantClient() throws Exception {
        if ("disabled".equals(qdrantHost) || qdrantHost == null || qdrantHost.isBlank()) {
            log.warn("[QDRANT] qdrant.host=disabled — RAG vector search is disabled in this profile. " +
                     "Returning a disconnected client; RAG endpoints will return an error message.");
            // Point at localhost — will fail when used. Callers must handle gracefully.
            // We do NOT return null to avoid NullPointerExceptions in @Autowired fields.
            return new QdrantClient(QdrantGrpcClient.newBuilder("localhost", 6334, false).build());
        }

        log.info("[QDRANT] Connecting to {}:{} tls={}", qdrantHost, qdrantPort, qdrantUseTls);

        QdrantGrpcClient.Builder grpcBuilder = QdrantGrpcClient.newBuilder(qdrantHost, qdrantPort, qdrantUseTls);

        // Add API key for Qdrant Cloud
        if (qdrantApiKey != null && !qdrantApiKey.isBlank()) {
            grpcBuilder.withApiKey(qdrantApiKey);
        }

        return new QdrantClient(grpcBuilder.build());
    }
}
