package com.lms.module.ai.service;

import com.lms.kafka.event.RagDocumentIngestionEvent;
import com.lms.kafka.producer.KafkaProducerService;
import com.lms.module.ai.entity.RagDocument;
import com.lms.module.ai.repository.RagDocumentRepository;
import com.lms.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagIngestionRequestServiceTest {

    @Mock private RagDocumentRepository repository;
    @Mock private KafkaProducerService producer;
    @InjectMocks private RagIngestionRequestService service;

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void queuesTheDocumentThenPublishesAVersionedRequestForTheCurrentTenant() {
        UUID course = UUID.randomUUID();
        TenantContext.setCurrentTenant("acme");
        RagDocument previouslyFailed = RagDocument.builder().courseId(course).objectKey("k.pdf").filename("k.pdf")
                .status(RagDocument.Status.FAILED).errorMessage("old error").build();
        when(repository.findByCourseIdAndObjectKey(course, "k.pdf")).thenReturn(Optional.of(previouslyFailed));

        service.requestIngestion(course, "k.pdf", "k.pdf");

        assertThat(previouslyFailed.getStatus()).isEqualTo(RagDocument.Status.UPLOADED);
        assertThat(previouslyFailed.getErrorMessage()).isNull();
        verify(repository).save(previouslyFailed);

        ArgumentCaptor<RagDocumentIngestionEvent> sent = ArgumentCaptor.forClass(RagDocumentIngestionEvent.class);
        verify(producer).publishDocumentIngestionEvent(sent.capture());
        assertThat(sent.getValue().getSchemaVersion()).isEqualTo(1);
        assertThat(sent.getValue().getTenantId()).isEqualTo("acme");
        assertThat(sent.getValue().getCourseId()).isEqualTo(course);
        assertThat(sent.getValue().getMinioKey()).isEqualTo("k.pdf");
        assertThat(sent.getValue().getEventId()).isNotBlank();
    }
}
