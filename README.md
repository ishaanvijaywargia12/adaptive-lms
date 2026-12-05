# 🎓 Socrates: RAG-Powered Learning Platform

[![CI — Build & Test](https://github.com/ishaanvijaywargia12/adaptive-lms/actions/workflows/ci.yml/badge.svg)](https://github.com/ishaanvijaywargia12/adaptive-lms/actions/workflows/ci.yml)

Socrates is a multi-tenant learning platform built with Spring Boot and React: courses, quizzes, certificates,
gamification, live classes, and AI answers from course PDFs. A portfolio project; the sections below say
what has been verified and what has not.

**Hosted demo:** currently down (see [Deployment](#deployment)). Run it locally with the command below.

## Quick start

Needs Docker Desktop. Python 3 is only used for the optional end-to-end check.

```bash
cd infra
cp .env.example .env      # optional: add a free GEMINI_API_KEY for AI answers
docker compose up -d --build
```

Open **http://localhost** once `docker compose ps` shows the backend as healthy (about a minute after the build).

| Login (password `Demo1234!`) | Role |
|---|---|
| `student@demo.com` | Student |
| `instructor@demo.com` | Instructor |
| `admin@demo.com` | Admin |
| `student@acme.com`, etc. | Same roles in a second tenant, with separate data |

These passwords are public. Set `lms.seed.*-password` before exposing a real deployment.

Verify everything end to end:

```bash
python3 scripts/smoke_test.py
```

It logs in through the real OAuth2 flow and exercises each feature below through the API.

| Service | URL |
|---|---|
| App | http://localhost |
| Swagger UI | http://localhost/swagger-ui.html |
| MinIO console | http://localhost:9001 (`minioadmin` / `minioadmin123`) |
| Qdrant dashboard | http://localhost:6333/dashboard |
| Captured email (MailHog) | http://localhost:8025 |

Port 80 taken? Set `LMS_HTTP_PORT=8088` and `APP_BASE_URL=http://localhost:8088` in `infra/.env`.

## Architecture

```
Browser ── nginx ──┬── React SPA
                   └── Spring Boot ──┬── PostgreSQL   one schema per tenant, Flyway
                       backend       ├── Redis        answer cache, leaderboards, rate limits
                                     ├── Kafka        event-driven workflows
                                     ├── Qdrant       RAG vectors (search)
                                     └── MinIO        PDFs, videos, certificates
                                           │
                       Kafka ─── ingestion-service ──┴── MinIO → chunk → embed → Qdrant (write)
```

PDF ingestion runs in its own Spring Boot service, `ingestion-service/`, connected to the backend only
through Kafka events. [docs/ingestion-service.md](docs/ingestion-service.md) explains the split.

| Layer | Technology |
|---|---|
| Frontend | React 18, Vite, TypeScript, TanStack Query, Tailwind, oidc-client-ts |
| Backend | Spring Boot 3.2, Java 17, Maven |
| Auth | Spring Authorization Server: OAuth2/OIDC with PKCE, hosted inside the backend |
| Database | PostgreSQL 15, schema-per-tenant, 27 JPA entities, Flyway |
| Cache | Redis 7 |
| Messaging | Apache Kafka (KRaft mode), 18 topics. In-process `sync` mode for hosting without a broker |
| Vector DB | Qdrant 1.9 |
| AI | LangChain4j: local all-MiniLM-L6-v2 embeddings (384 dims) and Google Gemini |
| Storage | MinIO (S3-compatible) |
| Real time | WebSocket/STOMP over SockJS |

## Features

- **Multi-tenancy:** each tenant has its own schema. Tokens are bound to a tenant, so a client-supplied
  `X-Tenant-ID` header cannot reach another tenant's data.
- **Login and roles:** student, instructor and admin, with server-side checks on each endpoint.
- **Courses:** instructors build courses with text, video, PDF and quiz lessons. Admins approve them.
- **Quizzes:** correct answers are only sent after submission, and grading happens on the server.
- **AI doubt resolution:** PDFs are chunked into Qdrant, and answers come from the top 5 tenant-filtered
  chunks through Gemini, with Redis caching. See [RAG_IMPLEMENTATION.md](RAG_IMPLEMENTATION.md).
- **Certificates:** generated as a PDF with a QR code on course completion, with public verification.
- **Gamification:** points, badges, streaks, and weekly and all-time leaderboards on Redis sorted sets.
- **Notifications:** stored in the database and pushed live over WebSocket.
- **Live classes:** scheduling, chat, hand-raising and join events over STOMP, with your own camera preview.
- **Plagiarism check:** word-count cosine similarity against other submissions for the same assignment.

## Not built yet

- **Peer video in live classes.** Signaling messages are relayed, but nothing creates a WebRTC connection,
  so participants do not see each other.
- **Assignments have an API but no UI.** They can be created, submitted, graded and checked for plagiarism
  through the API (Swagger), not from the frontend. File submissions also lack an upload endpoint.
- **Tenant onboarding.** New tenants are added through `LMS_EXTRA_SEED_TENANTS`, not an admin screen.
- **Silent session renewal.** Sessions last an hour, then the app asks you to sign in again.

## Development

Run just the infrastructure in Docker and the backend and frontend from source:

```bash
cd infra && docker compose up -d postgres redis kafka kafka-init qdrant minio minio-init mailhog
cd backend && mvn spring-boot:run            # Java 17+, Maven 3.9
cd ingestion-service && mvn spring-boot:run  # indexes uploaded PDFs, port 8081
cd frontend && npm install && npm run dev    # http://localhost:5173
```

```bash
cd backend && mvn test            # unit and integration tests; integration tests need Docker running
cd ingestion-service && mvn test  # unit tests plus Testcontainers (Kafka, Qdrant, MinIO)
cd frontend && npx tsc --noEmit
```

`docker compose logs -f backend` streams logs. `docker compose down -v` deletes all data.

Set `VITE_AUTH_AUTHORITY=http://localhost:8080` when running the frontend on its dev server.

## Deployment

`render.yaml` describes the free-tier setup: Render (backend), Neon (PostgreSQL), Upstash (Redis), GitHub
Pages (frontend), and optionally Qdrant Cloud and any S3-compatible storage.

Limits to expect on Render's free plan (0.1 CPU, 512 MB), measured by running the same limits locally:

- **Cold start is about 3 minutes.** The service sleeps when idle, and waking it restarts the JVM.
- **AI doubts do not fit.** Loading the local embedding model runs out of memory at 512 MB, so keep
  `QDRANT_HOST` unset there. Everything else ran within the limit, peaking around 365 MB. Running RAG on
  this plan would mean switching to a hosted embedding API and re-indexing.
- Kafka is replaced by in-process events, so doubts are answered during the request rather than asynchronously.
- Without object storage there are no file uploads, and SMTP is blocked, so email features fail with a clear message.

[DEPLOYMENT.md](DEPLOYMENT.md) describes a Kubernetes route on a free Oracle VM. It has not been run against the current code.

## Project structure

```
backend/src/main/java/com/lms/
  config/      security, auth server, Kafka, Redis, RAG, seed data
  tenant/      tenant resolution and Hibernate schema routing
  kafka/       event producers and consumers
  module/      features: course, quiz, ai, certificate, gamification, live, ...
backend/src/main/resources/db/migration/
  public/      shared tables    tenant/  per-tenant tables
ingestion-service/  Kafka consumer: PDF → chunks → embeddings → Qdrant
contracts/     golden JSON for the events between backend and ingestion-service
frontend/src/  pages, components, lib (API client, auth)
infra/         docker-compose.yml, nginx, scripts/smoke_test.py, scripts/ingestion_decoupling_check.py
k8s/           Kubernetes manifests
render.yaml    Render blueprint
```

## License

MIT
