# Resume notes: ingestion-service split

Every number below was measured on 2026-12-05 on the local Docker Compose stack (Apple Silicon Mac).

## Lines

- Extracted Kafka-driven RAG ingestion (PDF → Tika → chunking → 384-dim embeddings → Qdrant) from
  a Spring Boot modular monolith into a separately deployable Spring Boot microservice, with versioned,
  contract-tested event schemas, retry with backoff plus dead-letter queue, and idempotent re-indexing;
  covered by Testcontainers integration tests against real Kafka, Qdrant and MinIO.
- Showed the services are decoupled: with the ingestion service stopped, 3 PDF uploads queued in Kafka
  and all were indexed within 4–9 s of restart (2 runs), and questions were then answered from them.

## What backs each claim

| Claim | Evidence |
|---|---|
| Separately deployable | `ingestion-service/` has its own `pom.xml`, Dockerfile, Compose service, `k8s/11-ingestion-service.yaml`, CI job and image. It shares no code or database with `backend/`: only Kafka topics, MinIO and Qdrant. |
| Versioned, contract-tested schemas | `schemaVersion` field; golden JSON in `contracts/`; each side's tests check it writes or reads that JSON. |
| Retry + DLQ | Spring Kafka `DefaultErrorHandler`: exponential backoff for transient errors, no retry for bad documents, then `lms.rag.document.ingestion.dlq` with exception headers. Integration tests cover a missing PDF and a malformed message. |
| Idempotent re-indexing | Deterministic Qdrant point IDs; integration test sends the same request twice and the point count is unchanged. |
| 4–9 s after restart | `infra/scripts/ingestion_decoupling_check.py`: measured 8.4 s, then 4.2 s, from `docker start` to all 3 documents INDEXED (1 s polling), including JVM startup. Consumer lag while stopped: 3. |
| End to end | `infra/scripts/smoke_test.py` passed every check with none skipped: upload, indexing by the new service, Gemini answer that quotes a fact only present in the PDF. |

Single-document timing from the smoke run, for interview context only: an 8-chunk PDF was indexed
760 ms after the service received the request.

## Don't claim

- "Microservices architecture" for the whole platform. It is one backend plus one extracted service.
  "Extracted a microservice" or "split into two services" is accurate.
- Throughput, scale or latency figures beyond the ones above. Nothing was load-tested.
- Kubernetes deployment of the new service. The manifest exists but was not applied to a cluster.

## Interview talking points

Details in `docs/ingestion-service.md`:

- **Why this seam:** the path was already asynchronous, it is CPU-heavy while the API is
  latency-sensitive, and its inputs and outputs are narrow (no Postgres or Redis needed).
- **Duplicated DTOs, not a shared jar:** keeps independent builds and deploys; golden-file tests catch drift.
- **At-least-once delivery made safe:** offsets are committed only after the outcome event is
  acknowledged; re-processing overwrites the same points.
- **Ordering:** events are keyed by courseId, and retries happen in place, so one course's outcomes
  arrive in request order.
