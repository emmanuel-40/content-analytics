# Deployment (Render + Supabase + Upstash, all free tiers)

Profile `prod` (`SPRING_PROFILES_ACTIVE=prod`). `application-prod.properties` maps
Render dashboard env vars onto Spring properties - the file itself hardcodes nothing
secret. Local values stay in `application.properties`.

### Production topology

```mermaid
flowchart TB
  Browser[Browser / SPA]
  Render[Render Web Service<br/>Spring Boot prod profile]
  SupaDB[(Supabase Postgres<br/>transaction pooler :6543)]
  Upstash[(Upstash Redis)]
  SupaStore[(Supabase Storage<br/>private S3 bucket)]
  Google[Google OAuth]
  Brevo[Brevo email]
  Gemini[Gemini AI]
  Paystack[Paystack]
  CloudAMQP[CloudAMQP<br/>durable jobs + email]

  Browser -->|HTTPS REST + STOMP /ws| Render
  Browser -->|authorization code| Google
  Google -->|redirect + userinfo| Render
  Render -->|Flyway V1-V20| SupaDB
  Render -->|cache, rate limits, idempotency| Upstash
  Render -->|temporary upload storage + cleanup| SupaStore
  Render -->|publish document + email jobs| CloudAMQP
  CloudAMQP -->|consume and settle| Render
  Render -->|outbox -> queue -> Brevo| Brevo
  Render -->|document analysis| Gemini
  Render -->|initialize + server-side verify| Paystack
  Paystack -->|HMAC-signed webhook| Render
```

## Contents

- [1. Provision backing services](#1-provision-backing-services)
- [2. Create the Render service](#2-create-the-render-service)
- [3. Set Render env vars](#3-set-render-env-vars)
- [4. Google redirect URI](#4-google-redirect-uri-optional-but-recommended)
- [5. Deploy and verify](#5-deploy-and-verify)
- [Rollback / notes](#rollback--notes)

## 1. Provision backing services

- **Supabase project**: Project Settings -> Database gives `PROJECTREF` + region.
  - Database: use the **transaction pooler** URL (port 6543) with `?prepareThreshold=0`;
    the pooler does not support prepared statements and Hibernate fails without it.
    `DB_USERNAME` is `postgres.PROJECTREF`. Keep the per-instance Hikari pool small
    (default 4) - the free tier connection budget is shared.
  - Storage: Storage -> Settings -> turn **S3 protocol ON**; Project Settings -> API ->
    create **S3 Access Keys**; Storage -> New bucket (PRIVATE, e.g. `content-analytics`).
    Endpoint: `https://<PROJECTREF>.supabase.co/storage/v1/s3`, path-style forced on.
- **Upstash Redis**: free tier, copy host/port/password.
- **CloudAMQP**: free "Lemur" plan is enough to start. Copy the `amqps://user:pass@host:port/vhost`
  URL into `RABBITMQ_URL`. The app declares two durable queues (`document-processing`,
  `email-delivery`) plus their dead-letter queues on boot.
- **Brevo**: free 300/day; sender address verified; API key.
- **Gemini** (optional): AI Studio key; without it analysis falls back to basic.

## 2. Create the Render service

The backend is a normal Docker Web Service. The SPA is deployed separately
(Vercel/Netlify) and calls the API directly; production cookies are
`SameSite=None; Secure`, which is what makes that cross-site call work.

- New -> Web Service -> this repo -> Runtime **Docker** (root `Dockerfile`).
  `render.yaml` is a Blueprint that creates the service and prompts for the
  secrets.
- Health check path for Render: `/api/health/live` (pure process liveness; no DB
  writes). Free instances sleep - the first request after idle is slow.
- **One UptimeRobot monitor** (like S2D): `https://<backend>.onrender.com/api/health/ping`
  every 5 minutes. It wakes the free Render service, pings Redis (keeps Upstash
  warm) and validates the DB with `isValid()` - all without writing a single
  `health_metrics` row. Returns 200 with `{"status":"UP","database":"UP","redis":"UP"}`
  or 503 when a dependency is down. Do **not** use `/api/health` for frequent
  pings: it persists several health metrics per call and grows the free DB.
- **Auto-deploy is off** (`autoDeployTrigger: off`). Create a Deploy Hook in
  Render -> service -> Settings and add its URL as the `RENDER_DEPLOY_HOOK_URL`
  secret in both GitHub repos. CI must pass before the hook is called.
- Deploy the SPA on Vercel with `VITE_API_URL=https://<backend>.onrender.com`
  (all API/WebSocket calls then go cross-origin). No proxy or custom domain is
  required.

### Cross-site cookies

`CookieUtil` and the CSRF repository pick `None` + `Secure` when
`app.cors.allowed-origins` contains `https`, and `Lax`/`Strict` over local HTTP.
This mirrors the S2D setup: localhost works as one site, production works across
Vercel and Render. `SameSite=None` requires HTTPS (both hosts provide it) and
the SPA must send `credentials: 'include'` (the API client already does).

## 3. Set Render env vars

Dashboard -> Environment -> Add (see the header table in `application-prod.properties`):

```
PORT=<auto-supplied by Render, do not hardcode>
SPRING_PROFILES_ACTIVE=prod
DATABASE_URL=jdbc:postgresql://postgres.PROJECTREF:PASSWORD@aws-0-REGION.pooler.supabase.com:6543/postgres?prepareThreshold=0&sslmode=require
DB_USERNAME=postgres.PROJECTREF
DB_PASSWORD=<supabase db password>
DB_POOL_SIZE=4
REDIS_HOST=<upstash host>
REDIS_PORT=6379
REDIS_PASSWORD=<upstash password>
RABBITMQ_URL=amqps://user:pass@host:port/vhost
# APP_QUEUE_TYPE defaults to rabbitmq. Only set APP_QUEUE_TYPE=async as a temporary
# fallback while the broker is down: outbox rows stay durable until it returns.
JWT_SECRET=<openssl rand -base64 64, MUST be 64+ bytes>
FRONTEND_URL=https://<your-spa>.vercel.app
CORS_ALLOWED_ORIGINS=https://<your-spa>.vercel.app
WEBSOCKET_ALLOWED_ORIGINS=https://<your-spa>.vercel.app
GOOGLE_CLIENT_ID=<optional, enables Google sign-in>
GOOGLE_CLIENT_SECRET=<optional>
AWS_S3_BUCKET_NAME=<bucket>
AWS_REGION=<e.g. eu-central-1>
AWS_ACCESS_KEY_ID=<supabase s3 key>
AWS_SECRET_ACCESS_KEY=<supabase s3 secret>
AWS_S3_ENDPOINT=https://<PROJECTREF>.supabase.co/storage/v1/s3
GEMINI_API_KEY=<optional>
BREVO_API_KEY=<optional>
EMAIL_FROM_ADDRESS=no-reply@yourdomain.com
PAYSTACK_SECRET_KEY=sk_test_xxx        # or sk_live_xxx when actually going live
PAYSTACK_PUBLIC_KEY=pk_test_xxx        # or pk_live_xxx to match the secret key
PAYMENTS_CALLBACK_URL=https://<your-spa>.vercel.app/payment/callback   # optional; defaults to FRONTEND_URL + /payment/callback
PAYMENTS_CURRENCY=NGN                  # NGN works on any Nigerian account; USD needs Paystack approval
# Optional reconciliation tuning (defaults shown):
# APP_PAYMENTS_RECONCILIATION_INTERVAL_MS=120000
# APP_PAYMENTS_RECONCILIATION_VERIFY_WINDOW_MINUTES=120
# APP_PAYMENTS_RECONCILIATION_ABANDON_AFTER_MINUTES=180
```

Packs are configured per currency in `application.properties`. The default is
NGN: 200_000/800_000/1_600_000 kobo (₦2,000/₦8,000/₦16,000). When Paystack
enables USD, set `PAYMENTS_CURRENCY=USD` and the app automatically uses the USD
list (200/800/1600 cents = `$2/$8/$16`); `currency` on every
initialize/verify call follows the same setting. Use `sk_test_`/`pk_test_` in
test mode; never mix test and live keys. The secret key verifies the webhook
HMAC and drives the server-side verify/reconciler, so it is required even if
the browser uses `/verify`.

In Paystack Dashboard -> Settings -> Webhooks, add:

```
https://<backend-host>/api/payments/webhook
```

Events: `charge.success`, `charge.failed` and `charge.abandoned` are handled.
The endpoint is public but HMAC-verified; duplicates are safe because dedupe
happens only after signature verification and server-side re-query. If the
webhook is not publicly reachable, the returning browser still reconciles
through `GET /api/payments/verify`, and `PaymentReconciliationScheduler`
re-queries recent `PENDING` checkouts every 2 minutes as a final safety net.
Test card: `4084 0840 8408 4081` (any future expiry, any CVC), test mode only.

## 4. Google redirect URI (optional but recommended)

Google Cloud Console -> Credentials -> the Web client -> Authorized redirect URIs, add:
`https://<backend-host>/login/oauth2/code/google`. Without it Google answers
`redirect_uri_mismatch`. `{baseUrl}` is derived from `X-Forwarded-Proto/Host`,
which is why the prod file pins `server.forward-headers-strategy=framework`
(Render terminates TLS at the edge and forwards plain HTTP).

## 5. Deploy and verify

1. Deploy; Flyway runs all migrations on boot through `V20` (validate mode - the
   schema must migrate, never be created by Hibernate). `V16` adds server-side
   refresh-token rotation; `V17` adds the document optimistic-lock column;
   `V18` renames the payment amount to USD cents; `V19` tracks source-file cleanup;
   `V20` adds the transactional email outbox. The
   migrations are Postgres-specific; the opt-in `FlywayMigrationTest` (see
   `docs/DEVELOPMENT.md`) validates them against a real Postgres before release.
2. `GET https://<backend>/api/health/ping` -> 200, `status: UP` (also the single UptimeRobot URL). `GET https://<backend>/actuator/health` and `GET https://<backend>/api/health` remain for detailed manual diagnostics.
3. `GET https://<backend>/api/auth/providers` -> `{"google":true}` once the Google
   env vars are set (false until then - frontend hides the button).
4. Register/login/refresh in the SPA; Google button -> `/auth/callback?status=success`.
5. Upload a document; analysis job completes; avatar upload serves a signed URL.

## Rollback / notes

- Roll back by redeploying the previous Render release. Note the migration mix:
  `V1`-`V12` are additive (new tables, nullable columns), so old code still runs
  on the newer schema; **`V13` drops the `company`/`job_title` columns**, so an
  older image that still selects those columns would break against a `V13`
  database. In practice the app no longer references them, but if you ever roll
  code back below the `V13` release, restore the columns first (Flyway has no
  down-migration by design).
- Never enable `server.ssl` on Render (no keystore exists; TLS ends at the proxy).
- Cookies flip Secure automatically on https origins; CSRF comes from `/api/auth/csrf`.
- Free-tier sleeps: point the one UptimeRobot monitor at
  `https://<backend>.onrender.com/api/health/ping` every 5 minutes. It keeps the
  instance and Redis warm without writing health metrics.
