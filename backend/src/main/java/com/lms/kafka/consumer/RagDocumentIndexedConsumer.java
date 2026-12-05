package com.lms.kafka.consumer;

import com.lms.kafka.event.RagDocumentIndexedEvent;
import com.lms.module.ai.entity.RagDocument;
import com.lms.module.ai.repository.RagDocumentRepository;
import com.lms.module.ai.service.RagCacheService;
import com.lms.tenant.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Records the ingestion-service's outcome for an uploaded document: its status in
 * {@code rag_documents}, and, once new chunks are searchable, eviction of cached answers for
 * that course, which may have been given without them.
 *
 * <p>Safe to receive twice: it only sets the document to the reported state.
 */
@Component
@Slf4j
public class RagDocumentIndexedConsumer {

    static final String TOPIC = "lms.rag.document.indexed";

    private final RagDocumentRepository ragDocumentRepository;
    private final RagCacheService ragCacheService;
    private final int vectorSize;

    public RagDocumentIndexedConsumer(RagDocumentRepository ragDocumentRepository,
                                      RagCacheService ragCacheService,
                                      @Value("${qdrant.collection.vector-size:384}") int vectorSize) {
        this.ragDocumentRepository = ragDocumentRepository;
        this.ragCacheService = ragCacheService;
        this.vectorSize = vectorSize;
    }

    // The ingestion-service sends plain JSON without a Java type header, so name the class here
    @KafkaListener(topics = TOPIC, groupId = "lms-rag-indexed-group", properties = {
            "spring.json.use.type.headers=false",
            "spring.json.value.default.type=com.lms.kafka.event.RagDocumentIndexedEvent"
    })
    public void onIndexed(RagDocumentIndexedEvent event) {
        if (event.vectorSize() != vectorSize) {
            // Queries would be embedded in a different space from the stored chunks
            log.error("[RAG-INDEXED] Ingestion-service embeds with {} ({} dims) but this backend expects {} dims",
                    event.embeddingModel(), event.vectorSize(), vectorSize);
        }

        String previousTenant = TenantContext.getCurrentTenant();
        TenantContext.setCurrentTenant(event.tenantId());
        try {
            RagDocument doc = ragDocumentRepository.findByCourseIdAndObjectKey(event.courseId(), event.minioKey())
                    .orElseGet(() -> RagDocument.builder()
                            .courseId(event.courseId())
                            .objectKey(event.minioKey())
                            .filename(Path.of(event.minioKey()).getFileName().toString())
                            .build());

            if (event.status() == RagDocumentIndexedEvent.Status.INDEXED) {
                doc.setStatus(RagDocument.Status.INDEXED);
                doc.setChunkCount(event.chunkCount());
                doc.setFileSizeBytes(event.fileSizeBytes());
                doc.setIndexedAt(LocalDateTime.ofInstant(event.occurredAt(), ZoneId.systemDefault()));
                doc.setErrorMessage(null);
            } else {
                doc.setStatus(RagDocument.Status.FAILED);
                doc.setErrorMessage(event.errorMessage());
            }
            ragDocumentRepository.save(doc);

            if (event.status() == RagDocumentIndexedEvent.Status.INDEXED) {
                ragCacheService.evictByCourse(event.tenantId(), event.courseId());
            }
            log.info("[RAG-INDEXED] {} course={} key={} chunks={} request={}",
                    event.status(), event.courseId(), event.minioKey(), event.chunkCount(), event.requestEventId());
        } finally {
            TenantContext.restore(previousTenant);
        }
    }
}
