package com.socrates.ingestion.pipeline;

import com.socrates.ingestion.config.IngestionProperties;
import com.socrates.ingestion.contract.DocumentIngestionRequested;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/** MinIO bytes → Tika text → chunks → 384-dim embeddings → Qdrant, for one uploaded document. */
@Service
@Slf4j
public class IngestionPipeline {

    public record Result(int chunkCount, long fileSizeBytes) {}

    private final DocumentStore documents;
    private final TextExtractor extractor;
    private final EmbeddingModel embeddingModel;
    private final ChunkVectorStore vectors;
    private final IngestionProperties.Chunking chunking;

    public IngestionPipeline(DocumentStore documents, TextExtractor extractor, EmbeddingModel embeddingModel,
                             ChunkVectorStore vectors, IngestionProperties props) {
        this.documents = documents;
        this.extractor = extractor;
        this.embeddingModel = embeddingModel;
        this.vectors = vectors;
        this.chunking = props.chunking();
    }

    public Result ingest(DocumentIngestionRequested request) throws Exception {
        byte[] bytes = documents.fetch(request.minioKey());
        String text = extractor.extract(bytes);
        List<String> chunks = TextChunker.chunk(text, chunking.size(), chunking.overlap());

        List<TextSegment> segments = chunks.stream().map(TextSegment::from).toList();
        List<List<Float>> embeddings = embeddingModel.embedAll(segments).content().stream()
                .map(Embedding::vectorAsList)
                .toList();

        vectors.replaceDocument(request.tenantId(), request.courseId(), request.minioKey(), chunks, embeddings);
        log.info("[INGEST] Indexed {} chunks ({} bytes) tenant={} course={} key={}",
                chunks.size(), bytes.length, request.tenantId(), request.courseId(), request.minioKey());
        return new Result(chunks.size(), bytes.length);
    }
}
