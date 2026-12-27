# TaskForge

[![CI/CD](https://github.com/rohitaoswal/taskforge/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/rohitaoswal/taskforge/actions/workflows/ci.yml)

TaskForge is a small distributed job scheduler built with Java 21, Spring Boot,
PostgreSQL and a React single-page frontend. It runs recurring, one-time and
on-demand backend jobs across independent workers, retries failures with
backoff, recovers work from crashed workers and keeps a complete run history.

## Overview

Small teams often need scheduled backend work without operating a large
workflow platform. A single in-process scheduled method cannot safely survive
restarts, coordinate several nodes, retry failures with backoff, preserve an
audit trail and restrict outbound HTTP destinations.

TaskForge uses PostgreSQL as both the source of truth and the work queue. The
API server materializes due schedules and serves the REST API. Workers pull
claimable runs from PostgreSQL using `FOR UPDATE SKIP LOCKED`; the API never
pushes jobs to workers. Each claimed attempt has its own fencing token, and
expired leases are recovered by surviving workers.

## Implemented Features

- User registration and login with BCrypt password hashing and JWT bearer
  authentication.
- Job types `HTTP`, `EMAIL` and `REPORT`, selected by type and parameters.
- Schedules `MANUAL`, `ONCE` and `CRON`, with per-job IANA time zones and
  duplicate-safe scheduled run materialization.
- Job create, list, view, edit, enable, disable, soft delete, trigger and
  schedule preview.
- Independent pull-based workers with configurable concurrency, heartbeats,
  leases, lease renewal, expired-lease recovery and claim-token fencing.
- Retries with exponential backoff, maximum attempts, non-retryable failures,
  per-attempt timeouts and `DEAD` terminal states.
- Run history, attempt details, ordered logs, result previews and CSV report
  downloads.
- Worker status listing (`LIVE`, `STALE`, `STOPPED`) and run diagnosis UI.
- Optional, disabled-by-default AI failure diagnosis through Spring AI and
  Ollama for `DEAD` runs.
- React/JavaScript UI with production Nginx serving, SPA fallback, runtime API
  configuration, security headers and responsive job/run/worker views.
- Production multi-stage Docker images, Docker Compose with PostgreSQL,
  Mailpit, API, two workers and frontend, plus a controlled demo override.
- GitHub Actions CI/CD with backend tests, frontend tests/build, Docker image
  builds, Playwright browser verification and GHCR publishing on `main`.

## Technology Stack

| Layer | Technology |
|---|---|
| Runtime | Java 21 |
| Backend | Spring Boot 4.1.3, Spring Security, Spring Data JPA, Flyway |
| Database | PostgreSQL 17, JDBC, `FOR UPDATE SKIP LOCKED`, JSONB parameters |
| Scheduling | Spring `CronExpression`, IANA time zones, database materializer |
| AI diagnosis | Spring AI 2.0.2 with Ollama; disabled by default |
| Build | Gradle 9.5.1 wrapper, Kotlin DSL (`build.gradle.kts`) |
| Frontend | React 19, React Router 7, Vite 8, plain JavaScript/JSX and CSS |
| Frontend tests | Vitest, Testing Library, Playwright |
| Delivery | Docker, Docker Compose, GitHub Actions, GHCR |

## Architecture

```mermaid
flowchart LR
    Browser["Browser<br/>React SPA"] -->|"HTTP + JWT"| Frontend["Nginx frontend<br/>runtime API config"]
    Frontend -->|"REST /api/**"| API["taskforge-api<br/>REST + scheduler tick"]
    API --> DB[("PostgreSQL<br/>jobs, runs, attempts, logs, workers")]
    API -.->|"optional, user-triggered<br/>DEAD runs only"| Ollama["Ollama<br/>local model"]

    WorkerA["taskforge-worker A"] -->|"claim / heartbeat / complete"| DB
    WorkerB["taskforge-worker B"] -->|"claim / heartbeat / complete"| DB
    WorkerA -->|"allow-listed HTTP"| HTTPTarget["HTTP target"]
    WorkerB -->|"allow-listed HTTP"| HTTPTarget
    WorkerA -->|"SMTP"| SMTP["Mailpit or configured SMTP"]
    WorkerB -->|"SMTP"| SMTP

    API -->|"materializes due runs"| DB
    DB -->|"PENDING / RETRY_WAIT work"| WorkerA
    DB -->|"PENDING / RETRY_WAIT work"| WorkerB
```

`taskforge-core` is a shared library containing domain entities, repositories,
execution contracts, retry policy, cron calculation, HTTP allow-list/SSRF
policy, validation and secret redaction. `taskforge-api` owns Flyway
migrations and serves authentication, job management, history, workers,
schedule preview and optional diagnosis. `taskforge-worker` owns polling,
claiming, heartbeats, lease renewal, lease recovery and job handlers.

## Scheduling and Distributed Execution

### Schedule materialization

The API runs a fixed-delay scheduler tick (default every 2000 ms). A `MANUAL`
job has no schedule; triggering it inserts a `MANUAL` run directly. `ONCE` and
`CRON` jobs store `next_run_at` in UTC. When a job is due, the materializer
inserts a `SCHEDULED` run with the due instant in `scheduled_for`, then moves
the job to its next occurrence. A unique database index on
`(job_id, scheduled_for)` prevents duplicate scheduled occurrences even when
multiple ticks or API instances race.

`CRON` expressions are evaluated in the job's configured IANA time zone using
Spring's `CronExpression`. TaskForge explicitly resolves daylight-saving gaps
and overlaps to one local wall-clock occurrence, stores instants in UTC and
returns ISO-8601 UTC timestamps from the API.

Disabling a job stops future materialization and rejects manual triggers, but
already-materialized pending runs remain claimable. Soft-deleting a job hides
it from normal listings, prevents unclaimed runs from being claimed and keeps
existing history readable.

### PostgreSQL locking and worker claim behavior

Workers pull due `PENDING` and `RETRY_WAIT` runs in one transaction. The claim
query joins the parent job, orders by `next_attempt_at` and run ID, and uses
`FOR UPDATE OF r, j SKIP LOCKED`. Each worker therefore locks only the rows it
can claim while another worker skips those rows and claims different work.

For each claimed run, the database:

1. Changes the run to `RUNNING`, increments `attempt_count`, records
   `claimed_by` and sets `lease_expires_at`.
2. Generates a new per-run UUID `claim_token` and stores it on both the run and
   the new `job_run_attempt` row.
3. Creates the attempt with status `RUNNING` and timestamps.

The claim token is a fence. Lease renewal, completion, failure completion and
log insertion all verify the token for the matching run and attempt. A stale
worker cannot overwrite a newer attempt's result or accept a completion after
its lease was recovered.

### Lease management and crash recovery

Workers register in the `worker` table, write heartbeats and renew active
attempt leases. The API's worker listing marks workers `LIVE`, `STALE` or
`STOPPED` using the shared heartbeat staleness threshold.

Every worker also runs a lease reaper. When a `RUNNING` run's
`lease_expires_at` is older than database time, the reaper atomically marks the
expired attempt `LEASE_EXPIRED`, clears the old claim fence and applies the
shared retry policy:

- If attempts remain, the run becomes `RETRY_WAIT` and becomes claimable after
  the configured backoff.
- If no attempts remain, the run becomes `DEAD`.

Another live worker then claims the run as a new attempt with a new claim
token. The original attempt remains in history as `LEASE_EXPIRED`. This is real
distributed recovery: no worker pushes a replacement and no status is changed
manually.

### Retry, timeout and failure handling

An attempt can finish as `SUCCEEDED`, `FAILED`, `TIMED_OUT` or `LEASE_EXPIRED`.
Handlers classify failures as retryable or non-retryable. Non-retryable
failures, invalid configuration, exhausted attempts or non-retryable HTTP
statuses produce `DEAD`; retryable failures produce `RETRY_WAIT` until
`maxAttempts` is reached.

Backoff is exponential:

```text
delay = min(maxBackoffSeconds, retryBackoffSeconds * 2^(attemptNumber - 1))
```

`timeoutSeconds` bounds each attempt. A timed-out handler is interrupted and
cancelled; if it ignores interruption, TaskForge counts it against a bounded
abandoned-thread budget so a broken handler cannot consume threads forever.
The worker's `maxBackoffSeconds` caps both normal retries and lease-expiry
recovery.

## Docker Compose Quick Start

Prerequisites: Docker with Docker Compose. No separate Java, Gradle or Node
installation is required for the containerized quick start.

```powershell
Copy-Item .env.example .env
```

Edit `.env` and set at least:

- `POSTGRES_PASSWORD` to a strong local password.
- `TASKFORGE_JWT_SECRET` to a random value of at least 32 bytes.

Then build and start the complete deployment:

```powershell
docker compose up -d --build
```

Default local endpoints:

| Service | Endpoint |
|---|---|
| Frontend | `http://127.0.0.1:3000` |
| API | `http://127.0.0.1:8080` |
| API health | `http://127.0.0.1:8080/api/health` |
| Mailpit UI | `http://127.0.0.1:8025` |
| Mailpit SMTP | `127.0.0.1:1025` |

PostgreSQL is not published to the host. API, frontend and Mailpit bind to
`127.0.0.1` by default. Two independent workers (`worker-a` and `worker-b`) run
against the same PostgreSQL database and taskforge network.

The default Compose configuration intentionally starts with:

- `TASKFORGE_HTTP_ALLOWED_HOSTS` empty.
- `TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS=false`.
- `TASKFORGE_HTTP_ALLOW_ANY_PUBLIC_HOST=false`.
- `TASKFORGE_AI_ENABLED=false`.

Stop the deployment without deleting data:

```powershell
docker compose down
```

Add `-v` only when you intend to delete the PostgreSQL named volume.

### Controlled demo override

`docker-compose.demo.yml` adds a controlled HTTP target and explicitly enables
private targets only for the exact allow-listed `demo-target` host. It does not
change the default Compose security posture.

```powershell
docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build
```

The demo target supports `/ok`, `/fail`, `/fail500`, `/slow?seconds=N` and
echoing methods. Use this override only for local demonstration and automated
verification.

## Local Development

Prerequisites: JDK 21, Node.js 24, npm and Docker.

### Database and Mailpit

Create `.env`, fill `POSTGRES_PASSWORD` and `TASKFORGE_JWT_SECRET`, then start
only the infrastructure services:

```powershell
docker compose up -d postgres mailpit
```

### Backend

The API and worker read environment variables directly; Gradle does not load
`.env` automatically. Set the required values in your shell or IDE run
configuration. For local host processes, the database URL is
`jdbc:postgresql://localhost:5432/taskforge` and SMTP points at
`localhost:1025`.

PowerShell example:

```powershell
$env:TASKFORGE_DB_URL = 'jdbc:postgresql://localhost:5432/taskforge'
$env:TASKFORGE_DB_USERNAME = 'taskforge'
$env:TASKFORGE_DB_PASSWORD = '<same value as POSTGRES_PASSWORD>'
$env:TASKFORGE_JWT_SECRET = '<random secret of at least 32 bytes>'
$env:TASKFORGE_CORS_ALLOWED_ORIGINS = 'http://localhost:5173'
$env:TASKFORGE_SMTP_HOST = 'localhost'
$env:TASKFORGE_SMTP_PORT = '1025'
$env:TASKFORGE_SMTP_TLS_MODE = 'NONE'

.\gradlew.bat :taskforge-api:bootRun
```

In a second terminal, set the same database and HTTP policy variables and
start one or more workers:

```powershell
.\gradlew.bat :taskforge-worker:bootRun
```

The API listens on `API_PORT` (default `8080`); the worker exposes its own
`GET /health` on `WORKER_PORT` (default `8081`).

### Frontend

```powershell
Set-Location frontend
npm ci
npm run dev
```

Vite serves the UI at `http://localhost:5173`. The API base URL resolves in
this order:

1. Runtime `window.__TASKFORGE_CONFIG__.API_BASE_URL` from
   `/runtime-config.js`.
2. Build-time `VITE_API_BASE_URL`.
3. `http://localhost:8080`.

The production frontend image generates `/runtime-config.js` from the
container's `API_BASE_URL` environment variable using JSON-safe escaping.
Compose sets that variable from `TASKFORGE_API_BASE_URL`.

## Testing

### Backend

```powershell
.\gradlew.bat clean build --no-daemon
```

The build compiles all modules, runs unit tests and runs Testcontainers-based
PostgreSQL integration tests. For tests only:

```powershell
.\gradlew.bat test --no-daemon
```

### Frontend

```powershell
Set-Location frontend
npm ci
npm test
npm run build
```

`npm test` runs the Vitest unit and component suite, including runtime API
configuration precedence and development fallback tests.

### Browser verification

On Windows, the existing isolated browser journey starts PostgreSQL, the API,
a worker, a local HTTP target, a built frontend and Playwright Chromium, then
cleans up:

```powershell
npm --prefix frontend ci
powershell -NoProfile -File scripts/verify-session-f.ps1
```

The same Playwright suite runs in CI against the built Docker demo deployment.
To run it manually against a running demo stack, set `E2E_API_URL`,
`E2E_FRONTEND_URL`, `E2E_TARGET_URL`, `E2E_SECRET` and `E2E_USER_PASSWORD`,
then run `npm --prefix frontend run test:e2e`.

### End-to-end release verification

PowerShell 7 is required. The release verifier builds the three images, starts
the default and demo Compose deployments on isolated project names, uses
generated throwaway credentials and cleans up all of its own containers and
volumes:

```powershell
pwsh -NoProfile -File scripts/verify-release.ps1
```

Use `-SkipBuild` to verify already-built local images:

```powershell
pwsh -NoProfile -File scripts/verify-release.ps1 -SkipBuild
```

It verifies authentication, default SSRF blocking, frontend/SPA/runtime
configuration, CORS preflight and actual responses, scheduled CRON execution,
three-attempt retry exhaustion with backoff, real worker termination and
distributed lease recovery with fencing, persisted attempt statuses and
measured recovery times. Any failed assertion exits non-zero.

## Configuration Reference

`.env.example` is the complete local Compose reference. Never commit `.env` or
real credentials.

### Compose, database and ports

| Variable | Purpose | Default / notes |
|---|---|---|
| `POSTGRES_DB` | PostgreSQL database name | `taskforge` |
| `POSTGRES_USER` | PostgreSQL user | `taskforge` |
| `POSTGRES_PASSWORD` | PostgreSQL password and application DB password | Required; no committed default |
| `TASKFORGE_API_PORT` | Host loopback port for API | `8080` |
| `TASKFORGE_FRONTEND_PORT` | Host loopback port for frontend | `3000` |
| `TASKFORGE_MAILPIT_UI_PORT` | Host loopback port for Mailpit UI | `8025` |
| `TASKFORGE_MAILPIT_SMTP_PORT` | Host loopback port for Mailpit SMTP | `1025` |
| `TASKFORGE_MAILPIT_MAX_MESSAGES` | Mailpit retained message cap | `500` |
| `TASKFORGE_DB_URL` | JDBC database URL for host-run applications | `jdbc:postgresql://localhost:5432/taskforge`; Compose uses the internal `postgres` host |
| `TASKFORGE_DB_USERNAME` | Application database user | `taskforge`; Compose uses `POSTGRES_USER` |
| `TASKFORGE_DB_PASSWORD` | Application database password | No committed default; Compose uses `POSTGRES_PASSWORD` |
| `API_PORT` | API server port | `8080` |
| `WORKER_PORT` | Worker health server port | `8081` |

### Authentication, CORS and frontend API

| Variable | Purpose | Default / notes |
|---|---|---|
| `TASKFORGE_JWT_SECRET` | JWT signing secret | Required; at least 32 UTF-8 bytes |
| `TASKFORGE_JWT_EXPIRY_SECONDS` | JWT lifetime | `1800` |
| `TASKFORGE_CORS_ALLOWED_ORIGINS` | Comma-separated exact browser origins; wildcards rejected | Application default `http://localhost:5173`; Compose default `http://localhost:3000,http://127.0.0.1:3000` |
| `TASKFORGE_API_BASE_URL` | Browser-facing API URL written into frontend runtime config | Compose default `http://localhost:8080` |
| `API_BASE_URL` | Direct frontend container runtime override | Set by Compose from `TASKFORGE_API_BASE_URL`; empty or `http(s)://...` only |
| `VITE_API_BASE_URL` | Vite development/build-time fallback | `http://localhost:8080` |

### HTTP job and SSRF policy

| Variable | Purpose | Default / notes |
|---|---|---|
| `TASKFORGE_HTTP_ALLOWED_HOSTS` | Comma-separated exact hosts or `.suffix` entries | Empty: deny by default |
| `TASKFORGE_HTTP_ALLOW_PRIVATE_TARGETS` | Permit allow-listed private/loopback targets | `false`; metadata/link-local/reserved ranges remain blocked |
| `TASKFORGE_HTTP_ALLOW_ANY_PUBLIC_HOST` | Skip the host allow-list for public addresses | `false`; private/reserved/metadata ranges remain blocked |

### Scheduler and workers

| Variable | Purpose | Default |
|---|---|---|
| `TASKFORGE_SCHEDULER_TICK_INTERVAL_MS` | API scheduler fixed delay | `2000` |
| `TASKFORGE_SCHEDULER_BATCH_SIZE` | Due jobs processed per tick | `100` |
| `TASKFORGE_SCHEDULER_TICK_ENABLED` | Enable API schedule materialization | `true` |
| `TASKFORGE_WORKER_ENABLED` | Enable worker polling loop | `true` |
| `TASKFORGE_WORKER_POLL_INTERVAL` | Claim polling interval | `2s` |
| `TASKFORGE_WORKER_CONCURRENCY` | Concurrent claims per worker | `1` |
| `TASKFORGE_WORKER_HEARTBEAT_INTERVAL` | Worker heartbeat and lease-renewal interval | `10s` |
| `TASKFORGE_WORKER_HEARTBEAT_STALE_AFTER` | Worker staleness threshold shared by API and workers | `30s` |
| `TASKFORGE_WORKER_LEASE_SECONDS` | Claim lease duration | `30` |
| `TASKFORGE_WORKER_REAPER_INTERVAL` | Expired-lease scan interval | `5s` |
| `TASKFORGE_WORKER_REAPER_BATCH_SIZE` | Expired leases processed per scan | `20` |
| `TASKFORGE_WORKER_MAX_BACKOFF_SECONDS` | Cap for retry and lease-recovery backoff | `3600` |
| `TASKFORGE_WORKER_MAX_ABANDONED_THREADS` | Cap for timed-out handlers that ignore interruption | `10` |
| `TASKFORGE_WORKER_VERSION` | Worker version recorded in the registry | `0.1.0-SNAPSHOT` |

### SMTP and email

| Variable | Purpose | Default |
|---|---|---|
| `TASKFORGE_SMTP_HOST` | SMTP host | Worker `localhost`; Compose `mailpit` |
| `TASKFORGE_SMTP_PORT` | SMTP port | `1025` |
| `TASKFORGE_SMTP_TLS_MODE` | `NONE`, `STARTTLS` or `SSL` | `NONE` |
| `TASKFORGE_SMTP_USERNAME` | SMTP username | Empty |
| `TASKFORGE_SMTP_PASSWORD` | SMTP password | Empty; credentials require TLS |
| `TASKFORGE_MAIL_FROM` | Sender address | `taskforge@taskforge.local` in Compose |
| `TASKFORGE_SMTP_CONNECTION_TIMEOUT_MS` | SMTP connect timeout | `5000` |
| `TASKFORGE_SMTP_READ_TIMEOUT_MS` | SMTP read timeout | `5000` |
| `TASKFORGE_SMTP_WRITE_TIMEOUT_MS` | SMTP write timeout | `5000` |
| `TASKFORGE_MAIL_MAX_RECIPIENTS` | Maximum recipients per email job | `10` |
| `TASKFORGE_MAIL_MAX_BODY_BYTES` | Maximum email body size | `100000` |

### Optional AI diagnosis

| Variable | Purpose | Default |
|---|---|---|
| `TASKFORGE_AI_ENABLED` | Enable Spring AI/Ollama diagnosis | `false` |
| `TASKFORGE_AI_BASE_URL` | Ollama base URL | `http://host.docker.internal:11434` in Compose; `http://localhost:11434` for host-run API |
| `TASKFORGE_AI_MODEL` | Ollama model name | `gemma2:2b` |
| `TASKFORGE_AI_TIMEOUT` | Model call timeout | `60s` |
| `TASKFORGE_AI_COOLDOWN` | Minimum wait before forced regeneration | `60s` |
| `TASKFORGE_AI_MAX_INPUT_BYTES` | Maximum redacted prompt input | `16384` |
| `TASKFORGE_AI_MAX_OUTPUT_CHARS` | Maximum accepted output characters | `4000` |
| `TASKFORGE_AI_MAX_LOG_LINES` | Maximum log lines included | `100` |
| `TASKFORGE_AI_MAX_OUTPUT_TOKENS` | Model output token limit | `800` |
| `TASKFORGE_AI_MAX_CONCURRENT_CALLS` | Concurrent diagnosis calls | `2` |
| `TASKFORGE_AI_MAX_QUEUED_CALLS` | Queued diagnosis calls | `4` |

### API request limits, demo and image metadata

| Variable | Purpose | Default |
|---|---|---|
| `TASKFORGE_API_MAX_BODY_BYTES` | Maximum API request body | `1048576` |
| `TASKFORGE_API_MAX_HEADER_BYTES` | Maximum total request header bytes | `16384` |
| `TASKFORGE_API_MAX_HEADER_COUNT` | Maximum request header count | `100` |
| `TASKFORGE_API_MAX_HEADER_VALUE_LENGTH` | Maximum single header value length | `4096` |
| `TASKFORGE_DEMO_HTTP_ALLOWED_HOSTS` | Allow-list used only by the demo override | `demo-target` |
| `TASKFORGE_IMAGE_TAG` | Local Compose image tag | `local` |
| `TASKFORGE_IMAGE_VERSION` | OCI image version build argument | `0.1.0-SNAPSHOT` |
| `TASKFORGE_VCS_REF` | OCI revision build argument | `unknown` |
| `TASKFORGE_SOURCE_URL` | OCI source build argument | Repository URL |

## Mailpit and Gmail SMTP

### Mailpit

Compose includes Mailpit at `mailpit:1025` on the internal network. Workers
default to `TASKFORGE_SMTP_HOST=mailpit`, `TASKFORGE_SMTP_PORT=1025` and
`TASKFORGE_SMTP_TLS_MODE=NONE`. Open `http://127.0.0.1:8025` to inspect
messages. Mailpit is a local testing service, not a production mail provider.

### Gmail SMTP

Use a Google app password supplied only through environment variables or a
secret manager. Do not place credentials in source files, images, logs or
committed `.env` files. Configure the worker:

```dotenv
TASKFORGE_SMTP_HOST=smtp.gmail.com
TASKFORGE_SMTP_PORT=587
TASKFORGE_SMTP_TLS_MODE=STARTTLS
TASKFORGE_SMTP_USERNAME=you@gmail.com
TASKFORGE_SMTP_PASSWORD=<app-password-from-secret-store>
TASKFORGE_MAIL_FROM=you@gmail.com
```

For implicit TLS, use port `465` with `TASKFORGE_SMTP_TLS_MODE=SSL`. TaskForge
rejects SMTP credentials when `TASKFORGE_SMTP_TLS_MODE=NONE`, verifies server
certificates and hostnames for TLS modes, and does not log raw provider
exceptions that could expose credentials. Gmail sends as the authenticated
account, so the configured sender should match the username.

## Ollama Integration

AI diagnosis is optional and disabled by default. When disabled, no model bean
is created and the diagnosis endpoint returns `AI_DIAGNOSIS_DISABLED`; the UI
shows an explanatory message. Scheduling, worker execution, retries and history
continue to work without Ollama.

To enable it:

```dotenv
TASKFORGE_AI_ENABLED=true
TASKFORGE_AI_BASE_URL=http://host.docker.internal:11434
TASKFORGE_AI_MODEL=gemma2:2b
```

Install and run Ollama on the host and pull the configured model, for example
`ollama pull gemma2:2b`. Diagnosis is user-triggered for `DEAD` runs through
`POST /api/runs/{runId}/diagnosis`. Input is bounded, redacted by
`SecretRedactor`, wrapped as untrusted data and sent without tool access;
output is length-limited, redacted and rendered as plain text, never HTML.
Concurrency, queueing, timeout, cooldown and output caps are configurable.

### Docker Desktop and Linux host connectivity

The API container in Compose maps `host.docker.internal` to the host gateway.
On Docker Desktop, the default `http://host.docker.internal:11434` reaches
Ollama running on the host. On Linux Docker Engine, the same `extra_hosts`
mapping provides the host gateway address; if the host firewall or Ollama bind
address blocks it, make Ollama listen on an address reachable by the container
(for example `OLLAMA_HOST=0.0.0.0:11434`) or point
`TASKFORGE_AI_BASE_URL` at a reachable host/IP. Binding Ollama to all
interfaces exposes it to the network, so restrict it with firewall rules. For a
host-run API outside Compose, the default base URL is
`http://localhost:11434`.

## GHCR Container Images

CI publishes three images after successful verification on pushes to `main`:

- `ghcr.io/rohitaoswal/taskforge-api`
- `ghcr.io/rohitaoswal/taskforge-worker`
- `ghcr.io/rohitaoswal/taskforge-frontend`

Every published image receives `latest` and the exact Git commit SHA tag. OCI
labels include `org.opencontainers.image.source`,
`org.opencontainers.image.revision` and `org.opencontainers.image.title`.

If the packages are private, authenticate with a token that has
`read:packages`, then pull:

```powershell
docker login ghcr.io
docker pull ghcr.io/rohitaoswal/taskforge-api:latest
docker pull ghcr.io/rohitaoswal/taskforge-worker:latest
docker pull ghcr.io/rohitaoswal/taskforge-frontend:latest
```

The Compose file uses local image names (`taskforge-api:local`,
`taskforge-worker:local`, `taskforge-frontend:local`). To run published images
with the same Compose deployment, retag them locally and skip builds:

```powershell
docker tag ghcr.io/rohitaoswal/taskforge-api:latest taskforge-api:local
docker tag ghcr.io/rohitaoswal/taskforge-worker:latest taskforge-worker:local
docker tag ghcr.io/rohitaoswal/taskforge-frontend:latest taskforge-frontend:local
docker compose up -d --no-build
```

## Security Model

- **Authentication and browser session:** registration uses BCrypt hashing;
  login returns a signed JWT. The frontend stores the token in
  `sessionStorage` and sends it in the `Authorization: Bearer ...` header. No
  session cookie is used, so CSRF is disabled for the stateless API.
- **Authorization:** `/api/health`, `/api/auth/register` and `/api/auth/login`
  are public; every other API route requires a valid JWT. The worker's
  `GET /health` is an unauthenticated process liveness probe on port `8081`.
- **CORS:** exact origins only, no wildcards, credentials disabled, limited
  methods and headers. Preflight requests are handled before JWT
  authentication.
- **SSRF and HTTP jobs:** deny-by-default host allow-list, `http`/`https` only,
  embedded credentials rejected, every resolved IPv4/IPv6 address checked,
  loopback/private/link-local/cloud-metadata/CGNAT/multicast/unspecified and
  reserved ranges blocked, DNS-rebinding protection by connecting to the
  validated address while preserving SNI/Host, and redirect revalidation with
  at most three redirects. Authorization headers are stripped on cross-host
  redirects.
- **Email jobs:** recipients, subject and body are validated and bounded;
  CR/LF injection is rejected; SMTP host, credentials, sender and timeouts come
  only from configuration; credentials require TLS.
- **Secrets and logs:** database credentials, JWT secret and SMTP credentials
  come from environment variables. Sensitive keys and headers are redacted
  before run logs, results, API responses and AI prompts. Logs and error
  messages are size-bounded.
- **Containers:** multi-stage builds keep JDK/Node build tools out of runtime
  images; API, worker and Nginx frontend run as non-root users; Compose blocks
  PostgreSQL host exposure, binds user-facing ports to loopback, disables AI
  and private HTTP targets by default and blocks unrestricted public hosts.
- **Frontend:** Nginx adds CSP, `X-Content-Type-Options`, `X-Frame-Options`,
  `Referrer-Policy` and `Permissions-Policy` headers, uses SPA fallback and
  generates runtime configuration with JSON-safe escaping.
- **CI/CD:** actions are pinned to full commit SHAs, workflow permissions are
  read-only by default, GHCR `packages: write` is granted only to the `main`
  publish job, and publishing uses the built-in `GITHUB_TOKEN` without exposing
  credentials to pull requests.

## GitHub Actions CI/CD

The workflow in `.github/workflows/ci.yml` runs on every push and pull request:

1. **Backend:** Java 21, Gradle caching, full compile/build and all unit,
   integration and Testcontainers tests; test reports are uploaded on failure.
2. **Frontend:** Node.js 24, npm caching, `npm ci`, full Vitest suite and
   production build.
3. **Docker and browser verification:** builds all three Docker images, starts
   the demo deployment, waits for every service health check and runs the
   Playwright browser journey. Pull requests build images but never publish.
4. **Publish:** runs only for a push to `refs/heads/main` after the three
   verification jobs succeed. It logs in with `GITHUB_TOKEN` and publishes all
   three images with `latest` and exact commit SHA tags and OCI metadata.

## Architectural Limitations

TaskForge deliberately documents these constraints rather than hiding them:

- **At-least-once execution rather than exactly-once execution.** A crash,
  timeout or lease expiry can cause an attempt to run again. HTTP jobs send
  `Idempotency-Key: <runId>` and email jobs use a deterministic `Message-ID`,
  but receivers must still make external side effects idempotent.
- **Possible duplicate emails following crashes.** SMTP has no transactional
  exactly-once guarantee with TaskForge's pull/lease model. A worker can send a
  message and crash before recording success, after which recovery may send it
  again.
- **Shared workspace.** All authenticated users share one workspace and can
  view and manage every job, run, log, worker and diagnosis. `created_by` is
  retained for auditing only and does not enforce per-user isolation.
- **No automatic data retention.** There is no retention scheduler or automatic
  cleanup in v1. `job_run`, `job_run_attempt` and `run_log` grow until an
  operator performs bounded maintenance cleanup.
- **No HTTP cookie-handshake support.** HTTP jobs send one request with optional
  configured headers and follow up to three validated redirects. They do not
  maintain a cookie jar or perform interactive login/cookie handshakes.
- **Limited recommendations from small local AI models.** The default
  `gemma2:2b` and other small local models can produce incomplete or incorrect
  suggestions, even after secret redaction and prompt delimiting. Treat AI
  diagnosis as advisory evidence-based guidance, not an authoritative root
  cause or automatic remediation.

Additional implementation limits: the outbound HTTP client is HTTP/1.1 only,
does not use proxy environment variables and relies on the JVM default TLS
trust store; there is no multi-tenancy, sharding, routing strategy, Redis,
message queue or Quartz.

## Acknowledgements

[XXL-JOB](https://github.com/xuxueli/xxl-job) (Copyright (c) 2015-present,
xuxueli; licensed GPL-3.0) was consulted only as an architectural design
reference. TaskForge does not copy, translate, port or adapt XXL-JOB code, SQL
or documentation, does not vendor it and does not depend on it. No TaskForge
license file is included in this repository.
