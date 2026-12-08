# Socrates

A multi-tenant learning platform (Spring Boot + React) where students ask questions about their course
and get answers grounded in the course's own PDFs, retrieved from a vector database and checked end to end.

![Java 17](https://img.shields.io/badge/Java-17-blue)
![Spring Boot 3.2](https://img.shields.io/badge/Spring%20Boot-3.2-green)
![React 18](https://img.shields.io/badge/React-18-61dafb)
![Kafka](https://img.shields.io/badge/Kafka-KRaft-black)
![Qdrant](https://img.shields.io/badge/Qdrant-1.9-red)

## Highlights

- **RAG over course PDFs:** Apache Tika text, 1,000-character chunks with 200-character overlap, local
  all-MiniLM-L6-v2 embeddings in Qdrant, top-5 chunks filtered by tenant and course, answered by Gemini
  through LangChain4j and cached in Redis.
- **Multi-tenancy:** one PostgreSQL schema per tenant (Flyway), tokens bound to their tenant, role checks on
  the server.
- **Ingestion as its own service ([PR #1](https://github.com/ishaanvijaywargia12/adaptive-lms/pull/1)):**
  with it stopped, 3 uploads waited in Kafka and were all indexed 4-9 s after restart (2 runs).
- **Verified end to end:** a smoke test logs in through the real OAuth2 PKCE flow, uploads a PDF with a
  made-up fact, and checks the AI answer quotes it.

## What it does

- **Courses:** instructors build courses from text, video, PDF and quiz lessons; admins approve them.
- **AI doubt resolution:** a student asks a question; the answer is generated only from excerpts of that
  course's PDFs, with the source chunks returned. See [RAG_IMPLEMENTATION.md](RAG_IMPLEMENTATION.md).
- **Quizzes:** correct answers are sent only after submission, and grading happens on the server.
- **Certificates:** PDF with a QR code on course completion, with public verification.
- **Gamification:** points, badges, streaks, weekly and all-time leaderboards on Redis sorted sets.
- **Notifications and live classes:** stored notifications pushed over WebSocket/STOMP; live-class
  scheduling, chat and hand-raising.
- **Plagiarism check:** word-count cosine similarity between submissions to the same assignment.

## Architecture

```mermaid
flowchart LR
  user["Browser"] --> nginx["nginx"]
  nginx --> spa["React SPA"]
  nginx --> api["Spring Boot backend<br/>REST API, OAuth2 auth server,<br/>doubt answering"]
  user -->|"PUT PDF via presigned URL"| minio["MinIO<br/>PDFs, videos, certificates"]
  api --> pg["PostgreSQL<br/>one schema per tenant"]
  api --> redis["Redis<br/>answer cache, leaderboards"]
  api -->|"ingestion requested"| kafka["Kafka"]
  subgraph ingest ["ingestion-service, added in PR 1"]
    ing["Tika, chunk, embed"]
  end
  kafka -->|"ingestion requested"| ing
  ing -->|"indexed or FAILED, DLQ"| kafka
  kafka -->|"indexed, doubt submitted"| api
  ing -->|"read PDF"| minio
  ing -->|"upsert vectors, only writer"| qdrant["Qdrant<br/>lms_course_chunks"]
  api -->|"top-5 search, tenant and course filter"| qdrant
  api -->|"prompt with excerpts"| gemini["Google Gemini"]
```

The ingestion-service is in this branch and lands on `main` with
[PR #1](https://github.com/ishaanvijaywargia12/adaptive-lms/pull/1); before it, the same pipeline ran
inside the backend.

- **Schema-per-tenant PostgreSQL.** Hibernate routes each request to the tenant's schema
  (`backend/.../tenant/`). The tenant comes from the token, so a client-supplied `X-Tenant-ID` header cannot
  reach another tenant's data.
- **One Qdrant collection, filtered on every query.** All searches go through `QdrantVectorRepository`,
  which always applies `tenantId` and `courseId` payload filters. Cheaper than a collection per tenant; the
  ingestion-service integration test checks one tenant's document counts zero points for another.
- **Ingestion split along an existing async seam.** Ingestion is CPU-heavy and bursty, the API is
  latency-sensitive, and the two talk only through Kafka. If ingestion is down, logins, the API and answers
  on already-indexed material keep working. Rationale: [docs/ingestion-service.md](docs/ingestion-service.md).
- **Versioned, contract-tested events.** Each service keeps its own DTOs; golden JSON in
  [contracts/](contracts/README.md) is checked by both test suites. Every event carries `schemaVersion`.
- **At-least-once and idempotent.** Transient failures retry with backoff (4 attempts); bad documents and
  malformed messages go to `lms.rag.document.ingestion.dlq` and a FAILED event. Point IDs are derived from
  tenant, course, file and chunk index, so re-indexing overwrites instead of duplicating.
- **Async answers with a cache.** A cache hit returns 200 at once; a miss returns 202, the question goes
  through Kafka, and the answer arrives by polling and a WebSocket notification.

## Results

All measured locally on the Docker Compose stack (Apple Silicon Mac) on 2026-12-05. Nothing was load-tested.

| Result | How it was measured | Evidence |
|---|---|---|
| Uploads survive the ingestion-service being down; indexed **8.4 s and 4.2 s** after restart (2 runs) | Script stops the container, uploads 3 PDFs, confirms consumer lag of 3, restarts it, and times `docker start` to all 3 documents INDEXED (1 s polling, includes JVM startup). Then asks a question only the new PDFs can answer. | [infra/scripts/ingestion_decoupling_check.py](infra/scripts/ingestion_decoupling_check.py), [RESUME_NOTES.md](RESUME_NOTES.md), PR #1 |
| End-to-end smoke test: every check passes, none skipped | Real OAuth2 PKCE login as the seeded users, then each feature through the public API: roles, course approval, PDF upload and indexing, grounded Gemini answer that must contain a fact only present in the PDF, at most 5 cited chunks, Redis cache hit, quizzes, certificates, leaderboards, notifications, live sessions, plagiarism, tenant isolation. Needs `GEMINI_API_KEY`; without it the answer checks are reported as skipped. | [infra/scripts/smoke_test.py](infra/scripts/smoke_test.py) |
| **32/32** backend tests and **17/17** ingestion-service tests pass | `mvn test` in each module. The ingestion suite includes a Testcontainers test against real Kafka, Qdrant and MinIO (idempotent re-index, DLQ, tenant isolation). | `backend/src/test`, `ingestion-service/src/test`, PR #1 |

Not measured: throughput, answer quality on a benchmark set, or retrieval accuracy. The smoke test checks one
planted fact, not a dataset.

## Quickstart

Needs Docker Desktop. Python 3 (standard library only) runs the end-to-end checks.

```bash
cd infra
cp .env.example .env          # optional: set GEMINI_API_KEY for AI answers
docker compose up -d --build
```

Open http://localhost once `docker compose ps` shows the backend as healthy (about a minute after the build).
Port 80 taken? Set `LMS_HTTP_PORT` and `APP_BASE_URL` together in `infra/.env`.

Seeded users, in two tenants with separate data (`demo` and `acme`): `student@demo.com`,
`instructor@demo.com`, `admin@demo.com`, and the same names `@acme.com`. They share one public demo password,
set by `lms.seed.*-password` in `DataSeeder` (also used by the smoke test). Change it before exposing a deployment.

```bash
python3 infra/scripts/smoke_test.py                  # end-to-end check of every feature
python3 infra/scripts/ingestion_decoupling_check.py  # stop ingestion, upload, restart, time it
```

| Service | URL |
|---|---|
| App | http://localhost |
| Swagger UI | http://localhost/swagger-ui.html |
| MinIO console | http://localhost:9001 |
| Qdrant dashboard | http://localhost:6333/dashboard |
| Captured email (MailHog) | http://localhost:8025 |
| Ingestion-service health | http://localhost:8081/actuator/health/readiness |

### Development

Infrastructure in Docker, services from source:

```bash
cd infra && docker compose up -d postgres redis kafka kafka-init qdrant minio minio-init mailhog
cd backend && mvn spring-boot:run            # Java 17+, Maven 3.9, port 8080
cd ingestion-service && mvn spring-boot:run  # indexes uploaded PDFs, port 8081
cd frontend && npm install && npm run dev    # http://localhost:5173
```

Set `VITE_AUTH_AUTHORITY=http://localhost:8080` when the frontend runs on its dev server.
`docker compose down -v` deletes all data.

## Tests

```bash
cd backend && mvn test            # unit + integration; integration tests need Docker running
cd ingestion-service && mvn test  # unit + Testcontainers (Kafka, Qdrant, MinIO)
cd frontend && npx tsc --noEmit   # type check
```

49 tests in total (32 backend, 17 ingestion-service), all passing in the last recorded run (PR #1).
[.github/workflows/ci.yml](.github/workflows/ci.yml) runs the frontend type check and build and both Maven suites.

## Tech stack

| Layer | Technology |
|---|---|
| Frontend | React 18, Vite, TypeScript, TanStack Query, Tailwind, oidc-client-ts |
| Backend | Java 17, Spring Boot 3.2, Spring Data JPA / Hibernate, Spring Batch, Maven |
| Auth | Spring Authorization Server inside the backend: OAuth2/OIDC with PKCE |
| Data | PostgreSQL 15 (schema per tenant, Flyway), Redis 7, MinIO (S3-compatible) |
| Messaging | Apache Kafka in KRaft mode; in-process `sync` mode for hosting without a broker |
| AI | LangChain4j, all-MiniLM-L6-v2 (384 dims, runs in the JVM), Google Gemini, Apache Tika, Qdrant 1.9 |
| Real time | WebSocket/STOMP over SockJS |
| Infra | Docker Compose, Kubernetes manifests in `k8s/`, GitHub Actions, Render blueprint |

## Limitations and honest scope

- **Hosted demo is not dependable.** `deploy-pages.yml` publishes the frontend to GitHub Pages, but it needs
  the backend from `render.yaml` on Render's free plan (0.1 CPU, 512 MB), which sleeps when idle and takes about
  3 minutes to wake. The local embedding model does not fit in 512 MB, so AI answers do not run there, Kafka
  is replaced by in-process events, and nothing indexes uploads. Run it locally for the full system.
- **Kubernetes is not verified.** The manifests in `k8s/` (including the ingestion-service) have not been
  applied to a cluster, and [DEPLOYMENT.md](DEPLOYMENT.md) has not been run against the current code.
- **Unused services.** Keycloak and Elasticsearch are still in the Compose file as opt-in profiles, but the app
  uses neither: the backend issues its own tokens, and course search queries PostgreSQL.
- **Not built yet:** peer video in live classes (signaling is relayed, but no WebRTC connection is made);
  a UI for assignments (API only, and no file-upload endpoint for submissions); a tenant onboarding screen
  (new tenants come from `LMS_EXTRA_SEED_TENANTS`); silent session renewal (sessions last an hour).
- **One embedding model in two places.** Backend and ingestion-service must use the same model; changing it
  means re-indexing every document.

## Repository layout

```
backend/src/main/java/com/lms/
  config/      security, auth server, Kafka, Redis, RAG, seed data
  tenant/      tenant resolution and Hibernate schema routing
  kafka/       event producers and consumers
  module/      features: course, quiz, ai, certificate, gamification, live, ...
backend/src/main/resources/db/migration/
  public/      shared tables      tenant/  per-tenant tables
ingestion-service/  Kafka consumer: PDF -> chunks -> embeddings -> Qdrant
contracts/     golden JSON for the events between backend and ingestion-service
frontend/src/  pages, components, API client, auth
infra/         docker-compose.yml, nginx, scripts/ (smoke test, decoupling check)
k8s/           Kubernetes manifests
render.yaml    Render blueprint
```

More detail: [RAG_IMPLEMENTATION.md](RAG_IMPLEMENTATION.md), [docs/ingestion-service.md](docs/ingestion-service.md),
[CHEAT_SHEET.md](CHEAT_SHEET.md).
