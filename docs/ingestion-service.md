# Ingestion service

`ingestion-service/` is a separate Spring Boot service that turns uploaded course PDFs into
searchable vectors. Until this change the same code ran inside `backend/`. This page records
why it was split out where it was, and how the two services stay in agreement.

```
 instructor uploads PDF
        │
        ▼
 ┌──────────────┐  lms.rag.document.ingestion.requested   ┌───────────────────┐
 │   backend    │ ─────────────── (Kafka) ──────────────▶ │ ingestion-service │
 │ API, auth,   │                                         │  MinIO → Tika →   │
 │ doubts, RAG  │ ◀────────────── (Kafka) ─────────────── │  chunk → embed →  │
 │ queries      │      lms.rag.document.indexed           │  Qdrant upsert    │
 └──────┬───────┘                                         └─────────┬─────────┘
        │ search (read only)                                        │ write (only writer)
        ▼                                                           ▼
                     Qdrant collection lms_course_chunks
```

## Who owns what

| | backend | ingestion-service |
|---|---|---|
| `rag_documents` table (Postgres, per tenant) | owns; updates it from the indexed event | never touches Postgres |
| Qdrant collection, its schema and payload indexes | searches only | only writer; creates the collection |
| Redis answer cache | evicts a course's answers when its document is indexed | none |
| Embedding model | embeds questions | embeds chunks |
| Topic `lms.rag.document.ingestion.requested` | produces | consumes |
| Topics `lms.rag.document.indexed`, `lms.rag.document.ingestion.dlq` | consumes the first | produces both |

## Why this seam

- **It was already asynchronous.** The backend published an event and a Kafka listener did the
  work. No user request waits on ingestion, so moving the listener to another process adds no
  latency anywhere and needs no new synchronous API.
- **The load is different.** Ingestion is CPU-heavy and bursty (Tika plus the ONNX embedding model,
  seconds to minutes per PDF). The API is latency-sensitive. In one JVM a large upload competed
  with user requests for CPU. Now each scales on its own: up to 3 ingestion replicas, one per
  request-topic partition.
- **Its inputs and outputs are narrow.** It reads one event and one MinIO object, and writes Qdrant
  points plus one event. It needs no Postgres, Redis, auth or tenant schema, so the split did not
  create a shared database.
- **Failure is contained.** If ingestion is down or crashing, the API, logins and doubts on
  already-indexed material keep working. Uploads queue in Kafka (see the decoupling check below).

The doubt-answering path (`RagDoubtConsumer`, `RagQueryService`) stayed in the backend: it needs
`doubt_sessions`, the Redis cache and the WebSocket push to the student, all of which live there.

## Event contracts and versioning

**Choice: duplicated DTOs plus a golden JSON file per event, tested from both sides.** There is no
shared Java module.

- Each service has its own class: backend `RagDocumentIngestionEvent` / `RagDocumentIndexedEvent`;
  ingestion-service `DocumentIngestionRequested` / `DocumentIndexed`.
- `contracts/*.v1.json` holds the agreed JSON. The producer's test asserts it writes exactly that
  JSON, and the consumer's test asserts it can read it (backend `IngestionContractTest`;
  ingestion-service `RequestContractTest` and `IngestionServiceIntegrationTest`).

Why not a shared module: the two services build independently. `backend/` is its own Docker build
context (Render builds it alone), and a shared jar would need a parent POM or a published artifact
just for two small records. It would also couple release timing: rebuild one service and you
silently pick up the other's class change. With the golden files, a change that breaks the other
side fails a test in the repo instead.

Rules:

1. **Every event carries `schemaVersion`.** Requests sent before the field existed have none and
   are read as version 1.
2. **Additive changes keep the version.** Add an optional field and both readers ignore what they
   do not know (Jackson `FAIL_ON_UNKNOWN_PROPERTIES` is off in Spring Kafka's deserializer;
   `backendToleratesFieldsAddedToTheIndexedEventLater` covers it).
3. **A breaking change** (rename, removed field, changed meaning) gets a new version and a new
   `contracts/*.v2.json`. The consumer learns v2 first and is deployed before the producer starts
   sending it. The ingestion-service dead-letters a version it does not know instead of guessing.
4. **No Java type headers.** Spring's `__TypeId__` header names a class in the sender's codebase.
   The ingestion-service ignores it and does not send one; each reader names its own class.
5. Messages are keyed by `courseId`, so all events for one course stay in order on one partition.

`occurredAt` on the request is the Jackson `LocalDateTime` array every backend event already uses.
The indexed event is new, so it uses an ISO-8601 UTC string.

## Failure and retry behaviour

Configured in `KafkaErrorHandlingConfig` (Spring Kafka `DefaultErrorHandler`).

| Failure | Example | What happens |
|---|---|---|
| Transient | MinIO, Qdrant or Kafka briefly unreachable | Retried in place with exponential backoff: 4 attempts at 2 s, 4 s, 8 s (`ingestion.retry.*`). |
| Permanent | object missing, PDF unparseable or with no text, unknown `schemaVersion` | No retry. |
| Poison message | not valid JSON | `ErrorHandlingDeserializer` turns it into an exception; no retry. The original bytes go to the DLQ. |

When the service gives up on a request, it:

1. publishes `DocumentIndexed` with `status: FAILED` and the reason, so the instructor sees
   FAILED instead of a document stuck in the queue; then
2. copies the record to `lms.rag.document.ingestion.dlq`, with Spring's `kafka_dlt-*` headers
   (original topic, partition, offset, exception class and message), for inspection and replay.
   Replaying is safe because indexing is idempotent.

Retrying in place blocks that partition, which keeps per-course order. Because embedding a long
PDF can take minutes, each poll takes one record (`max.poll.records=1`) and the poll interval
allows 15 minutes (`max.poll.interval.ms`), so a slow document does not trigger a rebalance.

**Delivery is at least once.** The listener acknowledges a record only after the indexed event
has been acknowledged by the broker (`ack-mode: record`, synchronous send). A crash between
writing Qdrant and publishing the event leads to the request being processed again, which the
next section makes safe.

## Idempotent re-indexing

There is no processed-event table. Processing the same request twice gives the same result:

- **Deterministic point IDs**: `UUID.nameUUIDFromBytes(tenantId|courseId|objectKey|chunkIndex)`.
  Indexing a file again overwrites the same points instead of adding copies. It is the same formula
  the backend used, so documents indexed before the split are overwritten in place, not duplicated.
- **Trim, don't wipe**: after upserting chunks `0..n-1`, it deletes that document's points with
  `chunkIndex >= n`. A re-uploaded file that got shorter loses its leftover chunks, and searches
  never see an empty document mid-re-index. The old code deleted everything first, which left a
  window with no chunks.
- **The backend handler only sets state**: an INDEXED event sets status, chunk count and time; a
  FAILED one sets status and reason. Receiving it twice changes nothing.

The integration test sends the same request twice and asserts the point count is unchanged. It
also re-indexes a shorter file and asserts the extra chunks are gone.

## Tenant isolation

Unchanged from before. Every point's payload has `tenantId`, `courseId` and `minioKey`, with
keyword indexes on them. The backend's search always filters on tenant and course. The tenant comes
from the request event, which the backend fills from the authenticated user's tenant. The
integration test checks that a document indexed for one tenant counts zero points for another.

## Health

- `GET :8081/actuator/health/liveness` – the process is up.
- `GET :8081/actuator/health/readiness` – also requires Qdrant to answer (`QdrantHealthIndicator`).
  Compose and the k8s readiness probe use it.

## Running it

```bash
cd infra && docker compose up -d --build                 # all services
cd ingestion-service && mvn test                         # unit + Testcontainers (Kafka, Qdrant, MinIO)
python3 infra/scripts/smoke_test.py                      # end to end, upload to grounded answer
python3 infra/scripts/ingestion_decoupling_check.py      # stop the service, upload, restart, measure
```

## Known limits

- In `LMS_EVENTS_MODE=sync` (the Render free-tier demo, no Kafka) nothing indexes uploads: that
  deployment has no object storage or embedding model anyway (see `render.yaml`).
- The embedding model is configured in both services. The indexed event carries the model name and
  vector size, and the backend logs an error if the size differs from its own, but changing the
  model still means re-indexing every document.
- A document's status shows UPLOADED from the moment it is queued until it is indexed. There is no
  separate "in progress" event.
