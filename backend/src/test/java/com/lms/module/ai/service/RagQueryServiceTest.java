package com.lms.module.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lms.kafka.event.RagDoubtSubmittedEvent;
import com.lms.kafka.producer.KafkaProducerService;
import com.lms.module.ai.dto.StructuredDoubtAnswer;
import com.lms.module.ai.entity.DoubtSession;
import com.lms.module.ai.entity.DoubtStatus;
import com.lms.module.ai.repository.DoubtSessionRepository;
import com.lms.module.ai.repository.QdrantVectorRepository;
import com.lms.module.ai.repository.QdrantVectorRepository.VectorChunkResult;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RagQueryServiceTest {

    private static final String TENANT = "tenant_demo";

    @Mock private EmbeddingModel embeddingModel;
    @Mock private ChatLanguageModel chatModel;
    @Mock private QdrantVectorRepository vectors;
    @Mock private RagCacheService cache;
    @Mock private DoubtSessionRepository sessions;
    @Mock private KafkaProducerService producer;

    private RagQueryService service;
    private final UUID courseId = UUID.randomUUID();
    private final UUID sessionId = UUID.randomUUID();
    private final DoubtSession session = DoubtSession.builder().build();

    private final RagDoubtSubmittedEvent event = RagDoubtSubmittedEvent.builder()
            .tenantId(TENANT).sessionId(sessionId).studentId(UUID.randomUUID())
            .courseId(courseId).questionText("What is the mascot?").build();

    @BeforeEach
    void setUp() {
        service = new RagQueryService(embeddingModel, chatModel, vectors, cache, sessions, producer, new ObjectMapper());
        ReflectionTestUtils.setField(service, "topK", 5);
        when(sessions.findById(sessionId)).thenReturn(Optional.of(session));
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
    }

    private VectorChunkResult chunk(String text) {
        return VectorChunkResult.builder().text(text).objectKey("pdfs/a.pdf").chunkIndex(0).score(0.9f).build();
    }

    @Test
    void retrievesTopFiveForTheEventsTenantAndCourseAndPromptsWithThem() {
        when(vectors.searchTopKWithDetails(eq(TENANT), eq(courseId), anyList(), eq(5)))
                .thenReturn(List.of(chunk("The mascot is a heron named Quillon")));
        when(chatModel.generate(anyString())).thenReturn("A heron named Quillon");

        service.resolveDoubt(event);

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(chatModel).generate(prompt.capture());
        assertThat(prompt.getValue()).contains("The mascot is a heron named Quillon", "What is the mascot?");
        assertThat(session.getStatus()).isEqualTo(DoubtStatus.RESOLVED);
        assertThat(session.getAnswerText()).isEqualTo("A heron named Quillon");
        verify(cache).put(eq(TENANT), eq(courseId), anyString(), any(StructuredDoubtAnswer.class));
        verify(producer).publishNotification(any());
    }

    @Test
    void noRetrievedChunksSkipsTheModelAndDoesNotCache() {
        when(vectors.searchTopKWithDetails(any(), any(), anyList(), anyInt())).thenReturn(List.of());

        service.resolveDoubt(event);

        verify(chatModel, never()).generate(anyString());
        verify(cache, never()).put(any(), any(), any(), any());
        assertThat(session.getStatus()).isEqualTo(DoubtStatus.RESOLVED);
    }

    @Test
    void modelFailureMarksFailedWithoutLeakingDetailOrCaching() {
        when(vectors.searchTopKWithDetails(any(), any(), anyList(), anyInt())).thenReturn(List.of(chunk("text")));
        when(chatModel.generate(anyString())).thenThrow(new RuntimeException("HTTP 500 internal detail"));

        service.resolveDoubt(event);

        assertThat(session.getStatus()).isEqualTo(DoubtStatus.FAILED);
        assertThat(session.getErrorMessage()).doesNotContain("internal detail");
        verify(cache, never()).put(any(), any(), any(), any());
    }

    @Test
    void missingApiKeyFailsWithAClearReasonInsteadOfAFakeAnswer() {
        when(vectors.searchTopKWithDetails(any(), any(), anyList(), anyInt())).thenReturn(List.of(chunk("text")));
        when(chatModel.generate(anyString()))
                .thenThrow(new IllegalStateException("AI answering is unavailable: GEMINI_API_KEY is not configured."));

        service.resolveDoubt(event);

        assertThat(session.getStatus()).isEqualTo(DoubtStatus.FAILED);
        assertThat(session.getErrorMessage()).contains("GEMINI_API_KEY");
        assertThat(session.getAnswerText()).isNull();
    }

    @Test
    void vectorSearchFailureIsAFailureNotAnEmptyAnswer() {
        when(vectors.searchTopKWithDetails(any(), any(), anyList(), anyInt()))
                .thenThrow(new RuntimeException("Vector search failed"));

        service.resolveDoubt(event);

        assertThat(session.getStatus()).isEqualTo(DoubtStatus.FAILED);
    }
}
