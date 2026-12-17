package com.lms.module.ai.service;

import com.lms.kafka.event.RagDocumentIngestionEvent;
import com.lms.kafka.producer.KafkaProducerService;
import com.lms.module.ai.entity.RagDocument;
import com.lms.module.ai.repository.RagDocumentRepository;
import com.lms.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Hands a stored PDF to the ingestion-service. The backend no longer embeds anything itself:
 * it records the document as UPLOADED (queued) and publishes the request; the document's
 * status changes when the ingestion-service's {@code lms.rag.document.indexed} event arrives.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RagIngestionRequestService {

    private final RagDocumentRepository ragDocumentRepository;
    private final KafkaProducerService kafkaProducerService;

    public void requestIngestion(UUID courseId, String objectKey, String filename) {
        RagDocument doc = ragDocumentRepository.findByCourseIdAndObjectKey(courseId, objectKey)
                .orElseGet(() -> RagDocument.builder()
                        .courseId(courseId)
                        .objectKey(objectKey)
                        .filename(filename)
                        .build());
        doc.setStatus(RagDocument.Status.UPLOADED);
        doc.setErrorMessage(null);
        ragDocumentRepository.save(doc);

        String eventId = UUID.randomUUID().toString();
        kafkaProducerService.publishDocumentIngestionEvent(RagDocumentIngestionEvent.builder()
                .eventId(eventId)
                .tenantId(TenantContext.getCurrentTenant())
                .occurredAt(LocalDateTime.now())
                .courseId(courseId)
                .minioKey(objectKey)
                .originalFilename(filename)
                .build());
        log.info("[RAG] Ingestion requested eventId={} course={} key={}", eventId, courseId, objectKey);
    }
}
