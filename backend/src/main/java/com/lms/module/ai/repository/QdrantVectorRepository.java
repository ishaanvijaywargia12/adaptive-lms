package com.lms.module.ai.repository;

import com.lms.config.RagConfig;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Points.*;
import lombok.Builder;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Read side of the Qdrant chunk collection. Writes (upserts, deletes, collection schema)
 * belong to the ingestion-service; the backend only searches.
 * <p>
 * Every search is filtered on {@code tenantId} and {@code courseId}, so no cross-tenant
 * data is ever returned.
 */
@Repository
@RequiredArgsConstructor
@Slf4j
public class QdrantVectorRepository {

    private final QdrantClient qdrantClient;

    @Data
    @Builder
    public static class VectorChunkResult {
        private String text;
        private String objectKey;
        private int chunkIndex;
        private float score;
    }

    // ─── Read ─────────────────────────────────────────────────────────────────

    /**
     * Searches Qdrant for top-K chunks and returns raw chunk text list (legacy helper).
     */
    public List<String> searchTopK(String tenantId, UUID courseId,
                                   List<Float> queryVector, int topK) {
        return searchTopKWithDetails(tenantId, courseId, queryVector, topK).stream()
                .map(VectorChunkResult::getText)
                .collect(Collectors.toList());
    }

    /**
     * Searches Qdrant for top-K chunks with source traceability (objectKey, chunkIndex, score).
     */
    public List<VectorChunkResult> searchTopKWithDetails(String tenantId, UUID courseId,
                                                          List<Float> queryVector, int topK) {
        if (qdrantClient == null) {
            log.warn("[QDRANT] Client is null — returning empty search results.");
            return List.of();
        }

        Filter tenantCourseFilter = Filter.newBuilder()
                .addMust(Condition.newBuilder()
                        .setField(FieldCondition.newBuilder()
                                .setKey("tenantId")
                                .setMatch(Match.newBuilder().setKeyword(tenantId).build())
                                .build()))
                .addMust(Condition.newBuilder()
                        .setField(FieldCondition.newBuilder()
                                .setKey("courseId")
                                .setMatch(Match.newBuilder().setKeyword(courseId.toString()).build())
                                .build()))
                .build();

        SearchPoints searchRequest = SearchPoints.newBuilder()
                .setCollectionName(RagConfig.QDRANT_COLLECTION)
                .addAllVector(queryVector)
                .setFilter(tenantCourseFilter)
                .setLimit(topK)
                .setWithPayload(WithPayloadSelector.newBuilder().setEnable(true).build())
                .build();

        try {
            List<ScoredPoint> results = qdrantClient.searchAsync(searchRequest).get();
            log.debug("[QDRANT] Found {} chunks for tenantId={} courseId={}", results.size(), tenantId, courseId);
            return results.stream()
                    .map(p -> {
                        Map<String, io.qdrant.client.grpc.JsonWithInt.Value> payload = p.getPayloadMap();
                        String text = payload.containsKey("text") ? payload.get("text").getStringValue() : "";
                        String key = payload.containsKey("minioKey") ? payload.get("minioKey").getStringValue() : "";
                        int idx = payload.containsKey("chunkIndex") ? (int) payload.get("chunkIndex").getIntegerValue() : 0;
                        return VectorChunkResult.builder()
                                .text(text)
                                .objectKey(key)
                                .chunkIndex(idx)
                                .score(p.getScore())
                                .build();
                    })
                    .collect(Collectors.toList());
        } catch (Exception e) {
            if (isMissingCollection(e)) {
                // The ingestion-service creates the collection with its first document
                log.warn("[QDRANT] Collection {} does not exist yet; nothing has been indexed", RagConfig.QDRANT_COLLECTION);
                return List.of();
            }
            log.error("[QDRANT] Search failed tenantId={} courseId={}: {}", tenantId, courseId, e.getMessage());
            throw new RuntimeException("Vector search failed", e);
        }
    }

    private static boolean isMissingCollection(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            // io.grpc.StatusRuntimeException, which is only on the runtime classpath
            if (t.getMessage() != null && t.getMessage().startsWith("NOT_FOUND")) {
                return true;
            }
        }
        return false;
    }
}
