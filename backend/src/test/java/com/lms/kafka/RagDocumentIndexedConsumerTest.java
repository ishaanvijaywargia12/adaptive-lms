package com.lms.kafka;

import com.lms.kafka.consumer.RagDocumentIndexedConsumer;
import com.lms.kafka.event.RagDocumentIndexedEvent;
import com.lms.module.ai.entity.RagDocument;
import com.lms.module.ai.repository.RagDocumentRepository;
import com.lms.module.ai.service.RagCacheService;
import com.lms.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RagDocumentIndexedConsumerTest {

    private static final UUID COURSE = UUID.randomUUID();
    private static final String KEY = "courses/c/lessons/l/notes.pdf";

    @Mock private RagDocumentRepository repository;
    @Mock private RagCacheService cache;

    private RagDocumentIndexedConsumer consumer() {
        return new RagDocumentIndexedConsumer(repository, cache, 384);
    }

    private static RagDocumentIndexedEvent event(RagDocumentIndexedEvent.Status status, String error) {
        return new RagDocumentIndexedEvent(1, "evt", "req", "acme", Instant.now(), COURSE, KEY,
                status, status == RagDocumentIndexedEvent.Status.INDEXED ? 12 : 0, 2048L,
                "all-minilm-l6-v2", 384, error);
    }

    @Test
    void indexedMarksTheDocumentSearchableAndDropsStaleCachedAnswers() {
        RagDocument queued = RagDocument.builder().courseId(COURSE).objectKey(KEY).filename("notes.pdf")
                .status(RagDocument.Status.UPLOADED).build();
        when(repository.findByCourseIdAndObjectKey(COURSE, KEY)).thenReturn(Optional.of(queued));

        consumer().onIndexed(event(RagDocumentIndexedEvent.Status.INDEXED, null));

        assertThat(queued.getStatus()).isEqualTo(RagDocument.Status.INDEXED);
        assertThat(queued.getChunkCount()).isEqualTo(12);
        assertThat(queued.getIndexedAt()).isNotNull();
        verify(repository).save(queued);
        verify(cache).evictByCourse("acme", COURSE);
    }

    @Test
    void failedKeepsTheReasonAndLeavesTheCacheAlone() {
        when(repository.findByCourseIdAndObjectKey(COURSE, KEY)).thenReturn(Optional.empty());

        consumer().onIndexed(event(RagDocumentIndexedEvent.Status.FAILED, "Document produced empty text content"));

        ArgumentCaptor<RagDocument> saved = ArgumentCaptor.forClass(RagDocument.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(RagDocument.Status.FAILED);
        assertThat(saved.getValue().getErrorMessage()).isEqualTo("Document produced empty text content");
        assertThat(saved.getValue().getFilename()).isEqualTo("notes.pdf");
        verifyNoInteractions(cache);
    }

    @Test
    void runsInTheEventsTenantAndRestoresTheCallersAfterwards() {
        AtomicReference<String> tenantDuringSave = new AtomicReference<>();
        when(repository.findByCourseIdAndObjectKey(COURSE, KEY)).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(inv -> {
            tenantDuringSave.set(TenantContext.getCurrentTenant());
            return inv.getArgument(0);
        });
        TenantContext.setCurrentTenant("demo");
        try {
            consumer().onIndexed(event(RagDocumentIndexedEvent.Status.INDEXED, null));
            assertThat(tenantDuringSave.get()).isEqualTo("acme");
            assertThat(TenantContext.getCurrentTenant()).isEqualTo("demo");
        } finally {
            TenantContext.clear();
        }
    }
}
