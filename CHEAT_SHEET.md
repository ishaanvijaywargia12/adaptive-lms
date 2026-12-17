# Socrates: RAG-Powered Learning Platform: Project Cheat Sheet

A study guide to how the code actually works.

## What it is

A multi-tenant learning platform: courses, quizzes, certificates, gamification, live classes and AI
answers from course PDFs. Each organization gets its own PostgreSQL schema.

## Tech stack

**Backend:** Java 17, Spring Boot 3.2, Spring Data JPA / Hibernate 6, Spring Authorization Server
(OAuth2/OIDC with PKCE, inside the backend), Spring WebSocket (STOMP), Spring Batch, LangChain4j.

**Data and infrastructure:** PostgreSQL 15 with Flyway, Redis 7, Apache Kafka (KRaft), Qdrant, MinIO,
MailHog for local email, Docker Compose.

**Frontend:** React 18, Vite, TypeScript, Tailwind CSS, TanStack Query, oidc-client-ts, STOMP over SockJS.

**In the repo but not used by the app:** Keycloak and Elasticsearch are optional Compose profiles left
over from earlier versions. Login moved to Spring Authorization Server, and course search queries
PostgreSQL through JPA.

## Key concepts

### Schema-per-tenant multi-tenancy

Three parts have to line up:

1. **Knowing the tenant.** `TenantFilter` reads the `X-Tenant-ID` header, subdomain or default tenant,
   looks it up in `public.tenants`, and stores the schema name in `TenantContext` (a ThreadLocal).
   After login, `JwtAuthenticationConverter` overrides it with the token's `tenant_id` claim. So a user
   cannot reach another tenant by editing a header.
2. **Telling Hibernate.** `JpaConfig` passes the connection provider and tenant resolver to Hibernate.
   Without this, Hibernate silently uses `public`, where tenant tables do not exist.
3. **Switching schema.** `MultiTenantConnectionProviderImpl.getConnection(tenant)` calls
   `connection.setSchema(tenant)` and resets it to `public` on release.

Flyway runs at startup (`FlywayMigrationRunner`): `db/migration/public` once, and `db/migration/tenant`
for each schema. Each schema has its own history table.

**A trap worth knowing:** the Hibernate session binds its tenant when it opens. Set the tenant *before* a
`@Transactional` method starts, or it runs against the wrong schema.

### Event-driven workflows

Services publish events through `KafkaProducerService`. `LmsEventConsumer` handles them: lesson completed
→ points and streak; quiz passed → points, ace bonus, badges; course completed → points and certificate.
`PlagiarismService` handles `lms.assignment.submitted`.

- **Idempotency:** `kafka_processed_events` records handled event ids per tenant, and point awards carry
  unique idempotency keys, because Kafka delivers at least once.
- **Two modes:** with `lms.events.mode=sync` the same handlers run in-process through `@EventListener`,
  so free hosting needs no broker. Handlers must restore (not clear) the tenant, because in sync mode
  they run on the request's own thread.

### RAG doubt resolution

See [RAG_IMPLEMENTATION.md](RAG_IMPLEMENTATION.md).

### Login

The backend is its own identity provider. The SPA redirects to `/oauth2/authorize` with a PKCE challenge,
the user signs in on the form at `/login`, and the SPA exchanges the code at `/oauth2/token`. There is no
client secret in the browser. `AuthServerConfig.jwtCustomizer` adds `roles`, `tenant_id` and `user_id` to
the tokens. Password hashes are BCrypt, in each tenant's `users` table. Signing keys come from
`APP_JWT_PRIVATE_KEY`/`APP_JWT_PUBLIC_KEY`; without them a key is generated at startup, and all tokens stop
working when the server restarts.

### Recommendations

Rule-based, not machine learning (`RecommendationService`). Each course not yet enrolled in is scored: +30 if its
category is one where the student averages under 70%, +20 for the next difficulty level, +10 if trending.
The top 5 are cached in Redis for an hour.

### Plagiarism check

`PlagiarismService` compares a submission with others on the same assignment using cosine similarity over
**raw word counts**. It is not TF-IDF, so common words count as much as rare ones. Text comes from the
submission body and, through Tika, any file in the submissions bucket.

### Live classes

STOMP over WebSocket carries chat, hand-raising and join events, and relays WebRTC signaling messages.
The connection is authenticated by `WebSocketAuthInterceptor`. **The browser only shows your own camera:**
nothing creates an `RTCPeerConnection` yet, so participants do not see each other's video.

## Where to look

| Topic | File |
|---|---|
| Tenant resolution | `tenant/TenantFilter.java`, `tenant/TenantContext.java` |
| Hibernate wiring | `config/JpaConfig.java`, `tenant/MultiTenantConnectionProviderImpl.java` |
| Migrations | `config/FlywayMigrationRunner.java`, `resources/db/migration/` |
| Demo data | `config/DataSeeder.java`, `config/DemoContentSeeder.java` |
| Login and tokens | `config/AuthServerConfig.java`, `security/` |
| API security | `config/SecurityConfig.java`, `config/WebSocketAuthInterceptor.java` |
| Events | `kafka/producer/KafkaProducerService.java`, `kafka/consumer/LmsEventConsumer.java` |
| RAG | `module/ai/service/`, `module/ai/repository/QdrantVectorRepository.java`, `config/RagConfig.java` |
| Certificates | `module/certificate/service/CertificateService.java` |
| End-to-end test | `infra/scripts/smoke_test.py` |
