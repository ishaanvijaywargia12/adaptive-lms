# Event contracts

Golden JSON for the events that cross the backend ↔ ingestion-service boundary. Each service keeps
its own Java class for these events, and both test suites read these files:

| File | Topic | Producer | Consumer |
|---|---|---|---|
| `rag-document-ingestion-requested.v1.json` | `lms.rag.document.ingestion.requested` | backend | ingestion-service |
| `rag-document-indexed.v1.json` | `lms.rag.document.indexed` | ingestion-service | backend |

The producer's test asserts it writes exactly this JSON; the consumer's test asserts it reads it.
A change that breaks either test is a contract change: see `docs/ingestion-service.md`.

`occurredAt` in the request is a Jackson `LocalDateTime` array, the format every backend event
already uses. The indexed event is new, so it uses an ISO-8601 UTC string.
