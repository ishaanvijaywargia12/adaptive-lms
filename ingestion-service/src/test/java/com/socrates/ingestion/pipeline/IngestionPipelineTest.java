package com.socrates.ingestion.pipeline;

import com.socrates.ingestion.config.IngestionProperties;
import com.socrates.ingestion.contract.DocumentIngestionRequested;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IngestionPipelineTest {

    private static final UUID COURSE = UUID.randomUUID();
    private static final DocumentIngestionRequested REQUEST = new DocumentIngestionRequested(
            1, "evt-1", "acme", LocalDateTime.now(), COURSE, "courses/x/notes.pdf", "notes.pdf");

    private final DocumentStore documents = mock(DocumentStore.class);
    private final TextExtractor extractor = mock(TextExtractor.class);
    private final ChunkVectorStore vectors = mock(ChunkVectorStore.class);
    private final EmbeddingModel embeddings = mock(EmbeddingModel.class);

    private final IngestionPipeline pipeline = new IngestionPipeline(documents, extractor, embeddings, vectors,
            new IngestionProperties(null, new IngestionProperties.Chunking(20, 5, 64), null, null, null));

    @Test
    @SuppressWarnings("unchecked")
    void embedsEveryChunkAndWritesThemUnderTheRequestsTenantCourseAndKey() throws Exception {
        when(documents.fetch("courses/x/notes.pdf")).thenReturn(new byte[1234]);
        when(extractor.extract(any())).thenReturn("alpha beta gamma delta epsilon zeta eta theta iota kappa");
        when(embeddings.embedAll(anyList())).thenAnswer(inv -> Response.from(((List<TextSegment>) inv.getArgument(0))
                .stream().map(s -> Embedding.from(new float[]{s.text().length(), 0f, 0f})).toList()));

        IngestionPipeline.Result result = pipeline.ingest(REQUEST);

        List<String> expectedChunks = TextChunker.chunk("alpha beta gamma delta epsilon zeta eta theta iota kappa", 20, 5);
        assertThat(result.chunkCount()).isEqualTo(expectedChunks.size()).isGreaterThan(1);
        assertThat(result.fileSizeBytes()).isEqualTo(1234);
        verify(vectors).replaceDocument(eq("acme"), eq(COURSE), eq("courses/x/notes.pdf"), eq(expectedChunks),
                argThat(v -> v.size() == expectedChunks.size()));
    }

    @Test
    void anUnreadableDocumentNeverReachesTheVectorStore() throws Exception {
        when(documents.fetch(any())).thenReturn(new byte[10]);
        when(extractor.extract(any())).thenThrow(new UnprocessableDocumentException("Document produced empty text content"));

        assertThatThrownBy(() -> pipeline.ingest(REQUEST)).isInstanceOf(UnprocessableDocumentException.class);
        verifyNoInteractions(vectors, embeddings);
    }

    @Test
    void pointIdsAreStableAndScopedByTenant() {
        assertThat(ChunkVectorStore.pointId("acme", COURSE, "k", 3)).isEqualTo(ChunkVectorStore.pointId("acme", COURSE, "k", 3));
        assertThat(ChunkVectorStore.pointId("acme", COURSE, "k", 3)).isNotEqualTo(ChunkVectorStore.pointId("demo", COURSE, "k", 3));
        // Same formula as the backend used before the split, so old points are overwritten, not duplicated
        assertThat(ChunkVectorStore.pointId("acme", COURSE, "k", 3))
                .isEqualTo(UUID.nameUUIDFromBytes(("acme|" + COURSE + "|k|3").getBytes()));
    }
}
