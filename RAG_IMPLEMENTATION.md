# RAG-Based AI Doubt Resolution in Socrates

How a student's question gets answered from course PDFs. Everything here describes the code as it
runs today, and `infra/scripts/smoke_test.py` exercises it end to end.

| Part | What is used |
|---|---|
| Embeddings | `all-MiniLM-L6-v2` through `langchain4j-embeddings-all-minilm-l6-v2`. Runs inside the JVM (ONNX), free, **384 dimensions** |
| Vector store | Qdrant 1.9, gRPC client, one shared collection `lms_course_chunks`, cosine distance |
| Answer generation | Google Gemini through `langchain4j-google-ai-gemini`. Model set by `GEMINI_MODEL`, default `gemini-3.5-flash-lite` |
| Text extraction | Apache Tika |
| Async pipeline | Kafka (`lms.events.mode=kafka`), or in-process events in `sync` mode |
| Answer cache | Redis, 24 h TTL |

## Why these choices

- **Local embeddings** cost nothing and need no network, but the model has to fit in memory
  (it adds a few hundred MB). A question and its documents must use the same model, so changing
  it means re-indexing everything.
- **Vector dimension is fixed when the collection is created.** `RagConfig` checks this at startup.
  It replaces an empty collection of the wrong size, and refuses to touch one that holds data.
- **One collection with payload filters** rather than one per tenant: simple and cheap, but isolation
  depends on every query carrying the filter. All of them go through `QdrantVectorRepository`, which
  always applies `tenantId` and `courseId`.

## Ingestion

```
Instructor uploads a PDF lesson in the Course Builder
  │  POST /api/lessons/{id}/upload-url        → presigned MinIO URL (signed for the public host)
  │  PUT  <presigned url>                     → browser sends the file straight to MinIO
  │  POST /api/lessons/{id}/confirm-upload    → LessonService.requestRagIngestion()
  ▼
rag_documents row = UPLOADED (queued); Kafka topic lms.rag.document.ingestion.requested (key: courseId)
  ▼
ingestion-service (separate deployable, see docs/ingestion-service.md)
  1. download bytes from MinIO
  2. Tika extracts text (no length limit; Tika's default silently stops at 100,000 characters)
  3. TextChunker: 1000-character sliding window, 200 overlap, ends chunks on a space
  4. embed all chunks and upsert to Qdrant in batches of 64 with payload
     { tenantId, courseId, minioKey, chunkIndex, text }
  5. delete this file's points past the new last chunk, so a shorter re-upload leaves no stale chunks
  6. publish lms.rag.document.indexed (INDEXED or FAILED)
  ▼
backend RagDocumentIndexedConsumer: status = INDEXED/FAILED, then evict this course's cached answers
```

Point ids are `UUID.nameUUIDFromBytes(tenantId|courseId|minioKey|chunkIndex)`, so re-indexing the same
file overwrites rather than duplicates. Indexing status is at `GET /api/v1/rag/materials/{courseId}`.
`POST /api/v1/rag/materials/{courseId}/ingest?minioKey=...` re-runs ingestion for a key the tenant owns.

## Answering a doubt

```
POST /api/v1/rag/doubts { courseId, question }
  │
  ├─ Redis HIT  → 200 with the answer (also saved to the student's history)
  │
  └─ MISS → save doubt_sessions row as PENDING
          → publish lms.rag.doubt.submitted (key: studentId)
          → 202 { sessionId }

RagDoubtConsumer → RagQueryService.resolveDoubt()
  1. embed the question (same MiniLM model)
  2. Qdrant top-5 search, filtered on tenantId AND courseId
  3. no chunks → "no relevant material" answer, no model call, not cached
  4. build the prompt: numbered excerpts plus the question, answer ONLY from the excerpts
  5. Gemini generates the answer
  6. cache it, mark RESOLVED with the sources as JSONB, send a notification
```

The frontend polls `GET /api/v1/rag/doubts/my` every 3 s while anything is pending, and also receives
the notification over WebSocket.

**Failures are explicit.** A missing key, a Gemini error or a Qdrant error ends as `FAILED` with a safe
message, and nothing is cached. Students see the reason in the UI; the full exception is in the logs.

## Redis cache

```
rag:answer:{tenantId}:{courseId}:{SHA-256(normalizedQuestion)}
```

The question is lowercased, stripped of punctuation and has whitespace collapsed first, so
`"What is polymorphism?"` and `"WHAT IS POLYMORPHISM!!"` share an entry. It is an exact-match cache after
normalization, **not** a semantic one: a reworded question is a miss. TTL is `rag.cache-ttl-hours`.
Redis problems count as a miss and never fail the request.

## Kafka

| Topic | Partitions | Purpose |
|---|---|---|
| `lms.rag.document.ingestion.requested` | 3 | Ingestion trigger |
| `lms.rag.document.indexed` | 3 | Ingestion outcome, from the ingestion-service back to the backend |
| `lms.rag.document.ingestion.dlq` | 1 | Requests the ingestion-service gave up on, after retries for transient errors |
| `lms.rag.doubt.submitted` | 6 | Doubt trigger |
| `lms.rag.doubt.dlq` | 1 | Doubt events whose handler threw |

A malformed message is logged and skipped by `ErrorHandlingDeserializer`. The services record most
failures on the database row themselves, so these DLQs only receive unexpected errors. Non-RAG topics
have no DLQ: they get Spring Kafka's default 10 fast retries, then the event is logged and skipped.

## Configuration

```yaml
gemini:
  api-key: ${GEMINI_API_KEY:}                     # without it, doubts fail with a clear message
  model: ${GEMINI_MODEL:gemini-3.5-flash-lite}
qdrant:
  host: ${QDRANT_HOST:localhost}                  # "disabled" switches off embeddings and search
  port: ${QDRANT_PORT:6334}                       # gRPC; 6333 is the REST API and web UI
  api-key: ${QDRANT_API_KEY:}                     # Qdrant Cloud only
  use-tls: ${QDRANT_USE_TLS:false}                # true for Qdrant Cloud
  collection:
    vector-size: 384                              # must match the embedding model
rag:
  chunk-size: 1000
  chunk-overlap: 200
  top-k: 5
  cache-ttl-hours: 24
```

Local Qdrant dashboard: http://localhost:6333/dashboard

## Try it

```bash
cd infra
cp .env.example .env      # add your free GEMINI_API_KEY from https://aistudio.google.com/apikey
docker compose up -d --build
python3 scripts/smoke_test.py
```

The test uploads a PDF containing a made-up fact and checks that the answer repeats it, which a model
could not do without retrieving the chunk. Google retires models over time: a doubt that fails with a
404 in the backend logs means `GEMINI_MODEL` needs updating.

## Known limits

- Needs more than 512 MB of memory: the embedding model runs out of heap at that limit when it first loads.
- Ingestion embeds and upserts one chunk at a time, so a long PDF takes a while. Batching would be faster.
- Answers are not checked for faithfulness to the excerpts; the prompt instruction is the only guard.
- Prompt injection from text inside a PDF is not defended against.
- Scanned PDFs have no text layer, so they end as `FAILED` ("empty text"). There is no OCR.
