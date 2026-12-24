# Content Analytics â€” Backend

## What this project is

**Content Analytics** is a freemium SaaS for people who work with documents â€”
writers, researchers, and small teams who need more than a file store. Users
upload PDFs and Office docs, get structured AI analysis (summary, key topics,
sentiment), and track usage against a monthly credit allowance they can top up.

This repository is the **backend API** that owns identity, billing, storage,
analysis jobs, and the credit ledger. The SPA is a separate frontend that talks
to this API over HTTPS (cookies + CSRF) and receives live job progress over
WebSocket.

In short: authenticate â†’ upload â†’ analyse (async, credit-gated) â†’ pay for more
credits when the free tier runs out â€” with credits granted only after a
server-side Paystack verification, never from a browser callback alone.

> **Frontend:** separate repository.
> <!-- FRONTEND-REPO-PLACEHOLDER: replace the URL below with the real repo when created. -->
> **Frontend repo:** `https://github.com/<org-or-user>/<frontend-repo>` _(placeholder â€” update when the repo exists)_
>
> Backend â†” frontend contracts:
> - `NEXT_PUBLIC_API_URL` â†’ this API origin
> - `GET /api/auth/providers`
> - `/auth/callback?status=...&reason=...` redirect (see [`docs/AUTHENTICATION.md`](docs/AUTHENTICATION.md))

## Table of contents

1. [What this project is](#what-this-project-is)
2. [Architecture](#architecture)
3. [Stack](#stack)
4. [Quickstart](#quickstart)
5. [Docker](#docker)
6. [Configuration](#configuration)
7. [Authentication](#authentication)
8. [Payments and credits](#payments-and-credits)
9. [Concurrency and idempotency](#concurrency-and-idempotency)
10. [API overview](#api-overview)
11. [Database and migrations](#database-and-migrations)
12. [Tests](#tests)
13. [Continuous integration](#continuous-integration)
14. [Deployment](#deployment)
15. [Repository map](#repository-map)
16. [Further docs](#further-docs)

---

## Architecture

Monolith layout: **controllers â†’ services â†’ JPA repositories â†’ PostgreSQL**.
Redis backs cache, login lockout, idempotency keys, and atomic rate-limit
counters. Document analysis and email delivery run on RabbitMQ (with an in-process
`@Async` fallback). Auth is one JWT cookie path for every caller; Google OAuth only
provisions into the same `users` table.

```mermaid
sequenceDiagram
  participant U as User / SPA
  participant API as PaymentService
  participant DB as payment_transactions
  participant RD as Redis dedupe
  participant PS as Paystack
  participant CR as CreditService

  U->>API: POST /api/payments/initialize
  API->>DB: INSERT and COMMIT PENDING row (reference = ca-uuid)
  API->>PS: initialize checkout (no tx open)
  API-->>U: checkoutUrl

  Note over PS,API: User pays on Paystack

  PS->>API: POST /api/payments/webhook (raw bytes + HMAC)
  API->>API: verify HMAC FIRST (reject forged body)
  API->>RD: claim dedupe key AFTER HMAC
  API->>PS: GET /transaction/verify/{reference} (no tx open)
  alt paid and amount/currency match and still PENDING
    API->>DB: REQUIRES_NEW lock row, credit ledger, status = SUCCESS
    API->>CR: purchaseCredits(user, credits, reference)
    API->>RD: mark processed (burn dedupe key)
  else already SUCCESS or terminal
    API-->>PS: ack, no second credit
  else unpaid or processing or provider lag
    API->>DB: keep PENDING, save raw webhook
    API->>RD: release claim so retry can succeed
  else explicit failed or abandoned or amount/currency mismatch
    API->>DB: status = FAILED or ABANDONED, no credits
    API->>RD: mark processed (terminal)
  end

  opt webhook or browser callback is missed
    API->>PS: scheduled reconciler re-queries recent PENDING rows
    API->>DB: same guarded settlement, ages out stale rows to ABANDONED
  end

  U->>API: GET /api/payments/verify?reference=...
  Note over API: Same applyVerifiedPayment path, owner-checked fallback
```

### Request lifecycle

```mermaid
sequenceDiagram
  participant B as Browser
  participant C as CORS / CSRF
  participant J as JwtAuthenticationFilter
  participant Ctrl as Controller
  participant Svc as Service
  participant DB as PostgreSQL

  B->>C: HTTP /api/...
  C->>J: filters
  Note over J: /oauth2/** and /login/oauth2/** are permitAll
  J->>Ctrl: SecurityContext set (if cookie valid)
  Ctrl->>Svc: @Transactional at service boundary
  Svc->>DB: JPA / Hikari
  Svc-->>B: JSON / cookies / redirect
```

### Document analysis pipeline

```mermaid
flowchart LR
  Upload[POST upload] --> Persist[Save Document UPLOADED]
  Persist --> AfterCommit[afterCommit publish]
  AfterCommit --> Queue{JobQueue}
  Queue -->|async| AsyncQ[AsyncJobQueue]
  Queue -->|rabbitmq| RMQ[RabbitMqJobQueue]
  AsyncQ --> Proc[DocumentProcessingService]
  RMQ --> Proc
  Proc --> Claim[claimForProcessing FOR UPDATE]
  Claim --> Extract[Extract text via StorageService]
  Extract --> Basic[Word / char counts]
  Basic --> Credits{hasCredits?}
  Credits -->|yes| Consume[consumeCredits FOR UPDATE]
  Consume --> AI[Gemini / Anthropic]
  Credits -->|no| Done[COMPLETED basic only]
  AI --> Done
  Done --> WS[WebSocket progress after commit]
  Proc -->|failure, under 3 attempts| Retry[resetForRetry to UPLOADED]
  Retry --> Proc
  Proc -->|failure, attempts = 3| Failed[FAILED + DLQ]
```

### Email delivery pipeline

```mermaid
flowchart LR
  Event["Register / resend / reset / verify / password change"] --> Outbox["email_outbox row in same DB transaction"]
  Outbox --> Pub["EmailOutboxPublisher guarded claim"]
  Pub --> EQ{EmailQueue}
  EQ -->|rabbitmq| RMQ["RabbitMqEmailQueue"]
  EQ -->|async fallback| Async["AsyncEmailQueue"]
  RMQ --> Cons["EmailJobListener manual ACK"]
  Async --> Deliver["EmailDeliveryService"]
  Cons --> Deliver
  Deliver --> Brevo["Brevo /smtp/email"]
  Deliver --> Sent["conditional markSent - duplicate deliveries are no-ops"]
```

The unique `dedupe_key` collapses repeated requests for the same logical email. A failed
provider call returns the row to `PENDING` for a bounded retry; exhausted rows become `FAILED`
and the delivery goes to a dead-letter queue.

More module detail: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

---

## Stack

| Layer | Choice |
|---|---|
| Runtime | Java 21, Spring Boot 4.0.6 (Maven `mvnw`) |
| Auth | Spring Security + JWT in HttpOnly cookies; `spring-boot-starter-oauth2-client` for Google (authorization-code only) |
| Data | Spring Data JPA + Flyway, PostgreSQL (local / Supabase prod) |
| Cache / realtime | Redis, STOMP WebSocket (`/ws`) |
| Storage | S3-compatible SDK (Supabase Storage prod), local filesystem for dev |
| AI | Google Gemini (default), Anthropic optional, `none` to disable |
| Payments | Paystack (test â†’ live via key swap) |
| Email | Brevo via transactional outbox + RabbitMQ (verification, reset, welcome, notifications) |
| Observability | Actuator (health / info / prometheus); JaCoCo report (check gate not enforced yet) |

---

## Quickstart

Prerequisites: JDK 21, Maven wrapper, PostgreSQL 15+, Redis.

```bash
# Local values live in src/main/resources/application.properties
./mvnw spring-boot:run

# Prod profile (Render: Supabase + Upstash)
SPRING_PROFILES_ACTIVE=prod ./mvnw spring-boot:run
```

API: `http://localhost:8080`.

---

## Docker

Multi-stage image (Maven/JDK 21 build â†’ slim JRE 21, unprivileged user, healthcheck).

| Already run Postgres/Redis/RabbitMQ locally | Fresh machine |
|---|---|
| `docker compose -f docker-compose.app.yml up --build` | `docker compose up --build` |

- **`docker-compose.app.yml`** â€” app only; reaches host services via `host.docker.internal`.
- **`docker-compose.yml`** â€” app + Postgres + Redis + RabbitMQ (avoid if host ports are taken).

API on `http://localhost:8080`. Uploads persist in a named `uploads` volume.

---

## Configuration

| File | Role |
|---|---|
| `application.properties` | Local Postgres/Redis, dev JWT, CORS/`FRONTEND_URL`, optional Google/Gemini/Brevo/Paystack |
| `application-prod.properties` | Secrets from Render env vars only |
| `application-test.properties` | In-memory H2, `create-drop`, no external deps |

Never hardcode production secrets. Local keys stay out of git when real.

---

## Authentication

Password + optional Google authorization-code flow. One JWT cookie pair for all sessions.

```mermaid
flowchart TD
  Start[Sign-in] --> Local{Password?}
  Local -->|yes| Login["POST /api/auth/login"]
  Local -->|Google| OAuth["GET /oauth2/authorization/google"]
  OAuth --> Google[Google consent]
  Google --> Callback["GET /login/oauth2/code/google"]
  Callback --> Prov[OAuthAccountProvisioner]
  Prov --> Find[Find by Google sub]
  Prov --> Link[Link verified email to LOCAL]
  Prov --> Create[Create passwordless GOOGLE user]
  Login --> Tokens[AuthService.issueTokens]
  Find --> Tokens
  Link --> Tokens
  Create --> Tokens
  Tokens --> Cookies["HttpOnly access + refresh cookies"]
  Cookies --> SPA["/auth/callback?status=success"]
```

- **Start:** `GET /oauth2/authorization/google`
- **Success:** `302 <FRONTEND_URL>/auth/callback?status=success`
- **Failure:** `302 ...?status=error&reason=<code>`  
  (`access_denied | link_conflict | email_unverified | state_mismatch | client_not_configured | error`)
- **Capability:** `GET /api/auth/providers` â†’ `{"google": true|false}`

Account rules: unverified Google emails rejected; first sign-in links by verified email or creates passwordless row; a row already linked to a *different* Google `sub` is never re-pointed (409).

Setup: [`docs/GOOGLE_OAUTH_SETUP.md`](docs/GOOGLE_OAUTH_SETUP.md).  
Design: [`docs/AUTHENTICATION.md`](docs/AUTHENTICATION.md).

---

## Payments and credits

Invariant: **credits move only when a PENDING `payment_transactions` row flips to SUCCESS** after a server-side Paystack re-query. The HMAC-verified webhook is the primary signal; the browser callback and the scheduled reconciler use that same guarded path, so a missed webhook cannot strand a paid charge. Browser input never mints credits on its own.

```mermaid
sequenceDiagram
  participant U as User / SPA
  participant API as PaymentService
  participant DB as payment_transactions
  participant RD as Redis dedupe
  participant PS as Paystack
  participant CR as CreditService

  U->>API: POST /api/payments/initialize
  API->>DB: INSERT and COMMIT PENDING row (reference = ca-uuid)
  API->>PS: initialize checkout (no tx open)
  API-->>U: checkoutUrl

  Note over PS,API: User pays on Paystack

  PS->>API: POST /api/payments/webhook (raw bytes + HMAC)
  API->>API: verify HMAC FIRST (reject forged body)
  API->>RD: claim dedupe key AFTER HMAC
  API->>PS: GET /transaction/verify/{reference} (no tx open)
  alt paid and amount/currency match and still PENDING
    API->>DB: REQUIRES_NEW lock row, credit ledger, status = SUCCESS
    API->>CR: purchaseCredits(user, credits, reference)
    API->>RD: mark processed (burn dedupe key)
  else already SUCCESS or terminal
    API-->>PS: ack, no second credit
  else unpaid or processing or provider lag
    API->>DB: keep PENDING, save raw webhook
    API->>RD: release claim so retry can succeed
  else explicit failed or abandoned or amount/currency mismatch
    API->>DB: status = FAILED or ABANDONED, no credits
    API->>RD: mark processed (terminal)
  end

  opt webhook or browser callback is missed
    API->>PS: scheduled reconciler re-queries recent PENDING rows
    API->>DB: same guarded settlement, ages out stale rows to ABANDONED
  end

  U->>API: GET /api/payments/verify?reference=...
  Note over API: Same applyVerifiedPayment path, owner-checked fallback
```

Credit packs are configurable per currency (`app.payments.packs`, minor units).
The shipped default is NGN: 10 â†’ 200_000 (â‚¦2,000), 50 â†’ 800_000 (â‚¦8,000),
120 â†’ 1_600_000 (â‚¦16,000). Set `PAYMENTS_CURRENCY=USD` after Paystack enables
USD on the account to use the USD list: 200 ($2.00), 800 ($8.00), 1_600
($16.00).

Admin-only `POST /api/subscription/purchase-credits` seeds balances for demos/tests â€” not the real money path.

---

## Concurrency and idempotency

How money and credits stay consistent under load:

| Concern | Mechanism |
|---|---|
| Concurrent credit spend | `SubscriptionRepository.findByUserIdForUpdate` â†’ `SELECT â€¦ FOR UPDATE` |
| Concurrent free-tier create | Unique `subscriptions.user_id` + catch `DataIntegrityViolationException` and re-read |
| Period rollover vs spend | Rollover under the same pessimistic lock in `consumeCredits` / `getOrCreateSubscription` |
| Payment double-delivery | Status guard (SUCCESS â†’ no-op) + unique `payment_transactions.reference` |
| Checkout client retries | `@Idempotent` + Redis (`Idempotency-Key`) on initialize |
| Webhook retries | HMAC verified first; Redis claim taken afterwards and released for retryable outcomes; DB status guard is authoritative |
| Missed webhook/callback | `PaymentReconciliationScheduler` re-queries recent PENDING checkouts every 2 minutes and ages never-confirmed rows out to `ABANDONED` |
| Login abuse | Redis lockout (`LoginAttemptService`) + atomic Redis fixed-window counters on login/register |
| Refresh-token replay | Single-use conditional `UPDATE` in `refresh_tokens`; reuse revokes the whole family and bumps `token_version` |
| Token invalidation | `users.token_version` embedded in **both** access and refresh JWTs; the filter checks it against the DB on every request |
| Document jobs | `SELECT â€¦ FOR UPDATE` claim + guarded status transitions; duplicate deliveries are no-ops, retries are bounded |
| Optimistic conflicts | JPA `@Version` on subscription / payment / credit / user / document rows |
| External calls | Provider HTTP (Paystack), storage I/O and queue publishes happen **outside** DB transactions; commits are completed before consumers can observe the work |

```mermaid
flowchart TD
  A[consumeCredits] --> L[findByUserIdForUpdate]
  L --> R{period expired?}
  R -->|yes| Roll[rollPeriod â€” purchased credits kept]
  R -->|no| Bal[Check availableCredits]
  Roll --> Bal
  Bal -->|insufficient| Err[InsufficientCreditsException]
  Bal -->|ok| Debit[Debit purchased first, then monthly]
  Debit --> Ledger[Append credit_transactions row]
```

---

## Rate limits and daily quotas

All counters live in Redis (`RateLimitingService` + `DailyQuotaService`) and are updated with atomic Lua scripts, so multiple instances share the same budget. Daily buckets reset at midnight UTC. Exceeded limits return HTTP `429` with `Retry-After` and a friendly `message` / `error` body.

| Scope | Limit | Where enforced |
|---|---|---|
| Any `/api/**` request per IP | 30 requests / 60 seconds (`app.rate-limit.general`) | `RateLimitingInterceptor` stops rapid button-mashing on every endpoint; `/api/health/**`, `/api/payments/webhook`, and CORS `OPTIONS` are exempt |
| Login / register per IP | 5 / 15 minutes and 3 / 15 minutes | Interceptor + `@RateLimited` + `LoginAttemptService` lockout |
| Brevo emails per recipient | 3 / day | `EmailDeliveryService` (hard cap on actual Brevo calls) + early 429 peek on register, resend verification, forgot password |
| Brevo emails globally | 15 / day | Same atomic daily check |
| Paystack checkout per user | 2 / day | `PaymentController.initialize` before a PENDING row is created |
| Paystack checkout globally | 20 / day | Same atomic daily check |
| Document analysis per user | 5 / day | `DocumentController.uploadDocument` and `retryProcessing` |
| Document analysis globally | 50 / day | Same atomic daily check |

Overrides are available via environment variables: `BREVO_EMAIL_DAILY_PER_USER`, `BREVO_EMAIL_DAILY_GLOBAL`, `PAYSTACK_DAILY_PER_USER`, `PAYSTACK_DAILY_GLOBAL`, `DOCUMENT_ANALYSIS_DAILY_PER_USER`, `DOCUMENT_ANALYSIS_DAILY_GLOBAL`. Redis outages fail open; PostgreSQL row locks, unique indexes, and tier credits remain the authoritative safety boundary.

---

## API overview

Base path `/api`. Auth cookies are HttpOnly; CSRF via `GET /api/auth/csrf`.

| Area | Endpoints |
|---|---|
| Auth | register, login, refresh, logout, verify-email, forgot/reset-password, csrf, **providers** |
| OAuth | `GET /oauth2/authorization/google`, `GET /login/oauth2/code/google` |
| Profile | GET/PUT profile, password change, avatar |
| Documents | upload / list / report / delete / analysis |
| Health metrics | CRUD + aggregates |
| Subscriptions | tier, ledger, admin purchase-credits |
| Payments | initialize, webhook, verify, history, status |
| Ops | `/actuator/health`, `/actuator/info`, `/actuator/prometheus` |

Full tables: [`docs/API.md`](docs/API.md).

---

## Database and migrations

Flyway (`spring.jpa.hibernate.ddl-auto=validate`) runs versioned SQL from
`src/main/resources/db/migration` on boot.

| Version | Purpose |
|---|---|
| V1â€“V10 | users, documents, health metrics, email/password tokens, profiles, avatars, password history, subscriptions/credits/audit, indexes |
| V11 | Google OAuth: `provider`, `provider_subject`, nullable `password`, unique `(provider, provider_subject)` |
| V12 | `payment_transactions` ledger (PENDING-first, unique `reference`) |
| V13 | Drop unused profile `company` / `job_title` |
| V14 | DB CHECK constraints (positive amounts, non-negative credits, period bounds) |
| V15 | JPA `@Version` columns + unique purchase / AI-analysis `reference_id` indexes |
| V16 | `refresh_tokens`: single-use rotation, family replay detection, hash-only storage |
| V17 | `documents.version` optimistic-lock column for guarded job transitions |
| V18 | `payment_transactions.amount_cents` - USD pricing (cents, not kobo) |
| V19 | `documents.source_file_deleted` - retriable cleanup after analysis |
| V20 | `email_outbox` - transactional, deduplicated, retriable email queue |

### Data model (core tables)

```mermaid
erDiagram
  USERS ||--o{ REFRESH_TOKENS : "1:N rotations"
  USERS ||--o| SUBSCRIPTIONS : "1:1 allowance"
  USERS ||--o{ CREDIT_TRANSACTIONS : "1:N ledger"
  USERS ||--o{ PAYMENT_TRANSACTIONS : "1:N checkouts"
  USERS ||--o{ DOCUMENTS : "1:N uploads"
  PAYMENT_TRANSACTIONS ||--o| CREDIT_TRANSACTIONS : "reference credits once"
  DOCUMENTS ||--o| CREDIT_TRANSACTIONS : "reference AI debit once"

  USERS {
    uuid id PK
    varchar email UK
    varchar username UK
    varchar provider
    varchar provider_subject
    boolean email_verified
    int token_version
  }
  REFRESH_TOKENS {
    uuid id PK
    uuid user_id FK
    uuid family_id
    varchar token_hash UK "SHA-256 only"
    varchar status "ACTIVE USED REVOKED"
    uuid replaced_by
    timestamp expires_at
  }
  SUBSCRIPTIONS {
    uuid id PK
    uuid user_id FK,UK
    varchar tier
    int monthly_credit_allowance
    int purchased_credits
  }
  PAYMENT_TRANSACTIONS {
    uuid id PK
    uuid user_id FK
    varchar reference UK
    varchar status "PENDING SUCCESS FAILED ABANDONED"
    int amount_cents
    int credits
  }
  CREDIT_TRANSACTIONS {
    uuid id PK
    uuid user_id FK
    varchar type
    varchar reference_id "unique per PURCHASE AI"
    int amount
  }
  DOCUMENTS {
    uuid id PK
    uuid user_id FK
    varchar status "UPLOADED PROCESSING COMPLETED FAILED"
    bigint version
    varchar file_key
  }
```

### Document status machine

```mermaid
stateDiagram-v2
  [*] --> UPLOADED : upload + commit
  UPLOADED --> PROCESSING : worker claim (FOR UPDATE)
  PROCESSING --> COMPLETED : guarded transition + results
  PROCESSING --> UPLOADED : retry with attempts left
  PROCESSING --> FAILED : retries exhausted
  UPLOADED --> FAILED : enqueue failed
  UPLOADED --> FAILED : delete rejected while PROCESSING only
  COMPLETED --> [*]
  FAILED --> UPLOADED : explicit retry endpoint
```

### Refresh token lifecycle

```mermaid
stateDiagram-v2
  [*] --> ACTIVE : login / OAuth / rotation
  ACTIVE --> USED : single-use claim (conditional UPDATE)
  USED --> REVOKED : replay detected -> revoke family + bump token_version
  ACTIVE --> REVOKED : logout / password change / timeout
  REVOKED --> [*]
```

---

## Tests

```bash
./mvnw test
```

Suite runs on H2 (`create-drop`), no network, injected `Clock` for deterministic
JWT expiry and billing periods.

Coverage highlights:

- **Google** â€” find/link/create, sub-mismatch refusal, providers flag, failure reasons
- **Payments** - signature, amount/currency mismatch, duplicate webhook, missed-webhook reconciler, stale-row aging, late settlement
- **JWT** â€” round-trip, expiry boundary, wrong signature
- **Credits** â€” available balance, period rollover preserving purchased credits
- **Storage / AI / rate limit** â€” unit + integration slices

---

## Continuous integration

GitHub Actions: [`.github/workflows/ci.yml`](.github/workflows/ci.yml) â€” build + test on push/PR.

---

## Deployment

Prod profile (`SPRING_PROFILES_ACTIVE=prod`):

1. Supabase Postgres **transaction pooler** (`:6543`, keep `?prepareThreshold=0`)
2. Upstash Redis, Supabase Storage (S3 gateway; private bucket; uploads only, source file deleted after analysis)
3. Render env vars from `application-prod.properties` (+ `GOOGLE_*`, `FRONTEND_URL`, `JWT_SECRET` 64+ bytes, Paystack keys)
4. Google redirect: `https://<backend-host>/login/oauth2/code/google`
5. Flyway on boot; health: `/actuator/health`

Runbook: [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md).

---

## Repository map

```
src/main/java/com/contentanalytics/
  config/           Security, CORS, CSRF, WebSocket, RabbitMQ, Clock
  controller/       Auth, Profile, Document, Payment, Subscription, Health
  service/          Auth, Credits, Documents, Storage, AI, Idempotency, RateLimit
  service/payment/  PaymentService, PaystackProvider
  security/         JWT filter/provider, TokenSessionValidator, OAuth handlers
  aspect/           Idempotency + rate-limit annotations
  entity/           User, RefreshToken, Document, Subscription, PaymentTransaction, â€¦
  repository/       JPA + pessimistic lock / conditional claim queries
  exception/        GlobalExceptionHandler + domain errors
src/main/resources/db/migration/   Flyway V1â€“V20
src/test/java/â€¦                    H2 suite + opt-in real-Postgres migration test
```

---

## Further docs

| Doc | Contents |
|---|---|
| [`docs/AUTHENTICATION.md`](docs/AUTHENTICATION.md) | Password + Google, cookies, `/auth/callback` |
| [`docs/GOOGLE_OAUTH_SETUP.md`](docs/GOOGLE_OAUTH_SETUP.md) | Google Cloud Console checklist |
| [`docs/API.md`](docs/API.md) | Endpoint reference |
| [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md) | Render + Supabase + Upstash |
| [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md) | Local dev |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Module overview |

