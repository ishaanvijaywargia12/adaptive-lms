package com.lms.module.ai.service;

import com.lms.common.service.MinioStorageService;
import com.lms.kafka.event.RagDocumentIngestionEvent;
import com.lms.module.ai.entity.RagDocument;
import com.lms.module.ai.repository.QdrantVectorRepository;
import com.lms.module.ai.repository.RagDocumentRepository;
import com.lms.tenant.TenantContext;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Orchestrates the full PDF/document-to-vector ingestion pipeline:
 * <ol>
 *   <li>Download document bytes from MinIO</li>
 *   <li>Extract plain text via Apache Tika</li>
 *   <li>Split into overlapping chunks (sliding window)</li>
 *   <li>Generate 384-dim embeddings via AllMiniLmL6V2 (LangChain4j)</li>
 *   <li>Clean up any stale chunks for this objectKey in Qdrant</li>
 *   <li>Upsert each chunk + embedding into Qdrant with tenant-aware payload</li>
 *   <li>Update {@link RagDocument} lifecycle status in the database</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DocumentIngestionService {

    @Value("${rag.chunk-size:1000}")
    private int chunkSize;

    @Value("${rag.chunk-overlap:200}")
    private int chunkOverlap;

    private final MinioClient minioClient;
    private final MinioStorageService minioStorageService;
    private final EmbeddingModel embeddingModel;
    private final QdrantVectorRepository qdrantVectorRepository;
    private final RagDocumentRepository ragDocumentRepository;
    private final RagCacheService ragCacheService;

    private static final Tika TIKA = new Tika();

    static {
        // Tika silently truncates extracted text at 100,000 characters by default,
        // which would drop everything after roughly the first 40 pages of a PDF.
        TIKA.setMaxStringLength(-1);
    }

    // ─── Public API ───────────────────────────────────────────────────────────

    /**
     * Processes the document referenced by {@code event.minioKey} and ingests all
     * chunks into Qdrant under the event's tenantId + courseId namespace.
     *
     * <p>Deliberately not {@code @Transactional}: embedding a long PDF takes minutes, which
     * would hold a database connection throughout and hide the INDEXING status until the end.
     * Each {@code save} commits on its own. The caller sets the tenant.
     */
    public void ingest(RagDocumentIngestionEvent event) {
        String tenantId = event.getTenantId();

        RagDocument ragDoc = ragDocumentRepository.findByCourseIdAndObjectKey(event.getCourseId(), event.getMinioKey())
                .orElseGet(() -> RagDocument.builder()
                        .courseId(event.getCourseId())
                        .objectKey(event.getMinioKey())
                        .filename(extractFilename(event.getMinioKey()))
                        .status(RagDocument.Status.UPLOADED)
                        .build());

        ragDoc.setStatus(RagDocument.Status.INDEXING);
        ragDoc.setErrorMessage(null);
        ragDocumentRepository.save(ragDoc);

        try {
            log.info("[INGEST] Downloading document from MinIO: key={}", event.getMinioKey());
            byte[] docBytes = downloadFromMinio(event.getMinioKey());
            ragDoc.setFileSizeBytes((long) docBytes.length);

            log.info("[INGEST] Extracting text via Tika ({} bytes)", docBytes.length);
            String rawText = extractText(docBytes);

            if (rawText == null || rawText.isBlank()) {
                log.warn("[INGEST] Tika extracted empty text for key={}.", event.getMinioKey());
                ragDoc.setStatus(RagDocument.Status.FAILED);
                ragDoc.setErrorMessage("Document produced empty text content");
                ragDocumentRepository.save(ragDoc);
                return;
            }

            List<String> chunks = chunkText(rawText);
            log.info("[INGEST] Created {} chunks (size={}, overlap={}) for courseId={}",
                    chunks.size(), chunkSize, chunkOverlap, event.getCourseId());

            // Delete stale chunks for this objectKey before upserting new ones
            qdrantVectorRepository.deleteByObjectKey(tenantId, event.getCourseId(), event.getMinioKey());

            int upserted = 0;
            for (int i = 0; i < chunks.size(); i++) {
                String chunk = chunks.get(i);
                if (chunk.isBlank()) continue;

                // LangChain4j AllMiniLmL6V2 → 384-dim float vector
                Embedding embedding = embeddingModel.embed(chunk).content();

                qdrantVectorRepository.upsert(
                        tenantId,
                        event.getCourseId(),
                        event.getMinioKey(),
                        i,
                        chunk,
                        embedding.vectorAsList()
                );
                upserted++;
            }

            ragDoc.setChunkCount(upserted);
            ragDoc.setStatus(RagDocument.Status.INDEXED);
            ragDoc.setIndexedAt(LocalDateTime.now());
            ragDocumentRepository.save(ragDoc);

            // Answers cached before this document existed may now be incomplete or wrong
            ragCacheService.evictByCourse(tenantId, event.getCourseId());

            log.info("[INGEST] Successfully indexed {}/{} chunks for courseId={} key={}",
                    upserted, chunks.size(), event.getCourseId(), event.getMinioKey());

        } catch (Exception e) {
            log.error("[INGEST] Ingestion failed for courseId={} key={}: {}",
                    event.getCourseId(), event.getMinioKey(), e.getMessage(), e);
            ragDoc.setStatus(RagDocument.Status.FAILED);
            ragDoc.setErrorMessage(e.getMessage());
            ragDocumentRepository.save(ragDoc);
        }
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private byte[] downloadFromMinio(String objectKey) throws Exception {
        String bucket = minioStorageService.getContentBucket();
        try (InputStream stream = minioClient.getObject(
                GetObjectArgs.builder()
                        .bucket(bucket)
                        .object(objectKey)
                        .build())) {
            return stream.readAllBytes();
        }
    }

    private String extractText(byte[] bytes) throws Exception {
        return TIKA.parseToString(new ByteArrayInputStream(bytes));
    }

    private List<String> chunkText(String text) {
        return chunkText(text, chunkSize, chunkOverlap);
    }

    /**
     * Sliding-window chunker: each chunk is at most {@code size} characters, overlaps the
     * previous one by {@code overlap}, and ends on a space where possible so words stay whole.
     */
    static List<String> chunkText(String text, int size, int overlap) {
        if (overlap >= size) {
            throw new IllegalArgumentException("chunk-overlap must be smaller than chunk-size");
        }
        List<String> chunks = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(start + size, text.length());
            if (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
                int lastSpace = text.lastIndexOf(' ', end);
                if (lastSpace > start) end = lastSpace;
            }
            String chunk = text.substring(start, end).strip();
            if (!chunk.isEmpty()) chunks.add(chunk);
            if (end == text.length()) break;
            // Always advance, even if a short word-boundary chunk is smaller than the overlap
            start = Math.max(end - overlap, start + 1);
        }
        return chunks;
    }

    private String extractFilename(String objectKey) {
        if (objectKey == null) return "document";
        int lastSlash = objectKey.lastIndexOf('/');
        return lastSlash >= 0 ? objectKey.substring(lastSlash + 1) : objectKey;
    }
}
