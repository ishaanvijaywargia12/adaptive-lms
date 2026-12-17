package com.socrates.ingestion.pipeline;

import com.socrates.ingestion.config.IngestionProperties;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.VectorsFactory;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Points.Condition;
import io.qdrant.client.grpc.Points.FieldCondition;
import io.qdrant.client.grpc.Points.Filter;
import io.qdrant.client.grpc.Points.Match;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.Range;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Write side of the shared Qdrant collection. This service is its only writer and owns its
 * schema (vector size, payload indexes); the backend only searches it, filtered by tenant.
 *
 * <p>Re-indexing a document is idempotent: point IDs are derived from
 * tenant|course|objectKey|chunkIndex, so indexing the same file again overwrites the same points,
 * and points past the new last chunk (left over when a re-uploaded file got shorter) are deleted.
 * Old chunks stay searchable until replaced, so a re-index never leaves an empty window.
 */
@Component
@Slf4j
public class ChunkVectorStore {

    private final QdrantClient qdrant;
    private final IngestionProperties.Qdrant config;
    private final int batchSize;
    private volatile boolean collectionReady;

    public ChunkVectorStore(QdrantClient qdrant, IngestionProperties props) {
        this.qdrant = qdrant;
        this.config = props.qdrant();
        this.batchSize = props.chunking().upsertBatchSize();
    }

    /** Point ID format kept identical to the backend's, so documents indexed before the split are overwritten, not duplicated. */
    static UUID pointId(String tenantId, UUID courseId, String objectKey, int chunkIndex) {
        return UUID.nameUUIDFromBytes((tenantId + "|" + courseId + "|" + objectKey + "|" + chunkIndex).getBytes());
    }

    public void replaceDocument(String tenantId, UUID courseId, String objectKey,
                                List<String> chunks, List<List<Float>> vectors) throws Exception {
        ensureCollection();
        List<PointStruct> batch = new ArrayList<>(batchSize);
        for (int i = 0; i < chunks.size(); i++) {
            batch.add(PointStruct.newBuilder()
                    .setId(PointIdFactory.id(pointId(tenantId, courseId, objectKey, i)))
                    .setVectors(VectorsFactory.vectors(vectors.get(i)))
                    .putAllPayload(Map.of(
                            "tenantId", ValueFactory.value(tenantId),
                            "courseId", ValueFactory.value(courseId.toString()),
                            "minioKey", ValueFactory.value(objectKey),
                            "chunkIndex", ValueFactory.value(i),
                            "text", ValueFactory.value(chunks.get(i))))
                    .build());
            if (batch.size() == batchSize) {
                qdrant.upsertAsync(config.collection(), batch).get();
                batch = new ArrayList<>(batchSize);
            }
        }
        if (!batch.isEmpty()) {
            qdrant.upsertAsync(config.collection(), batch).get();
        }
        qdrant.deleteAsync(config.collection(), documentFilter(tenantId, courseId, objectKey)
                .toBuilder()
                .addMust(Condition.newBuilder().setField(FieldCondition.newBuilder()
                        .setKey("chunkIndex")
                        .setRange(Range.newBuilder().setGte(chunks.size()))))
                .build()).get();
    }

    public long countChunks(String tenantId, UUID courseId, String objectKey) throws Exception {
        return qdrant.countAsync(config.collection(), documentFilter(tenantId, courseId, objectKey), true).get();
    }

    private static Filter documentFilter(String tenantId, UUID courseId, String objectKey) {
        return Filter.newBuilder()
                .addMust(keyword("tenantId", tenantId))
                .addMust(keyword("courseId", courseId.toString()))
                .addMust(keyword("minioKey", objectKey))
                .build();
    }

    private static Condition keyword(String key, String value) {
        return Condition.newBuilder().setField(FieldCondition.newBuilder()
                .setKey(key)
                .setMatch(Match.newBuilder().setKeyword(value))).build();
    }

    /** Lazy, so the service starts (and reports not-ready) while Qdrant is still coming up. */
    private void ensureCollection() throws Exception {
        if (collectionReady) return;
        synchronized (this) {
            if (collectionReady) return;
            String name = config.collection();
            if (qdrant.collectionExistsAsync(name).get()) {
                var info = qdrant.getCollectionInfoAsync(name).get();
                long size = info.getConfig().getParams().getVectorsConfig().getParams().getSize();
                if (size != config.vectorSize()) {
                    if (info.getPointsCount() > 0) {
                        throw new IllegalStateException("Collection " + name + " holds " + size
                                + "-dim vectors but the embedding model produces " + config.vectorSize());
                    }
                    log.warn("[QDRANT] Replacing empty {}-dim collection with {} dims", size, config.vectorSize());
                    qdrant.deleteCollectionAsync(name).get();
                }
            }
            if (!qdrant.collectionExistsAsync(name).get()) {
                qdrant.createCollectionAsync(name, VectorParams.newBuilder()
                        .setSize(config.vectorSize())
                        .setDistance(Distance.Cosine)
                        .build()).get();
                log.info("[QDRANT] Created collection {}", name);
            }
            // Creating an index that already exists is a no-op
            for (String field : List.of("tenantId", "courseId", "minioKey")) {
                qdrant.createPayloadIndexAsync(name, field, PayloadSchemaType.Keyword, null, null, null, null).get();
            }
            qdrant.createPayloadIndexAsync(name, "chunkIndex", PayloadSchemaType.Integer, null, null, null, null).get();
            collectionReady = true;
        }
    }
}
