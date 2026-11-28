# TaskForge

TaskForge is a small distributed job scheduler written in Java and Spring Boot.
It is designed to run on-demand, one-time and recurring backend jobs across
multiple workers, retry failures, and keep a complete run history.

> **Current status: M1 implemented and locally verified.** On 2026-12-19, a
> clean Gradle 9.5.1 wrapper build on Spring Boot 4.1.3 passed with all 9 tests
> green. The API connected to PostgreSQL 17.12 and returned HTTP 200 from
> `GET /api/health`; stopping PostgreSQL produced HTTP 503 with both statuses
> `DOWN`, and restarting PostgreSQL restored HTTP 200. The worker started
> independently on port 8081 and connected to the database. GitHub Actions has
> not run yet because the repository has not been pushed.

## Approved v1.0 scope

- On-demand (`MANUAL`), one-time (`ONCE`) and recurring cron (`CRON`) jobs.
- Job types `HTTP`, `EMAIL` and `REPORT`, behind a `JobHandler` abstraction.
- Authentication, job management and execution history.
- PostgreSQL-backed, pull-based workers using `FOR UPDATE SKIP LOCKED`.
- Multiple workers, retries, failure handling and monitoring.
- A plain React JavaScript (JSX), HTML and CSS frontend, chosen for a smaller,
  easier-to-read codebase the author can fully explain.
- Docker Compose for local orchestration and GitHub Actions for CI.

Out of scope: sharding, routing strategies, Redis, message queues, extra
microservices, Quartz, and user-uploaded code or scripts. Optional AI failure
diagnosis with Spring AI and Ollama is a later milestone.

## Problem statement

Small teams often need routine backend work to run on a schedule without
operating a large workflow platform. A single in-process `@Scheduled` method is
not enough when work must survive restarts, run safely on several nodes, retry
with backoff, leave an auditable history, and call only approved HTTP targets.

TaskForge uses PostgreSQL as both the source of truth and the work queue.
Workers pull due runs from the database; the API never pushes jobs to workers.

## Technology stack

| Layer | Technology |
|---|---|
| Language / runtime | Java 21 |
| Backend framework | Spring Boot 4.1.3 (pinned in `gradle/libs.versions.toml`) |
| Build | Gradle Kotlin DSL with Gradle Wrapper 9.5.1 |
| Database | PostgreSQL 17 (Docker Compose), Spring Data JPA / Hibernate, Flyway |
| Auth (planned) | Spring Security with JWT |
| Frontend (planned) | React with JavaScript (JSX), HTML and CSS |
| Tests | JUnit 5, Mockito, Spring MVC test support; Testcontainers planned |
| Delivery | Docker Compose and GitHub Actions |

No dependency is added without justification and approval. Maven is not used
and there is no `pom.xml`.

## Module structure

```text
TaskForge/
|-- AGENTS.md
|-- README.md
|-- build.gradle.kts
|-- settings.gradle.kts
|-- gradlew / gradlew.bat
|-- docker-compose.yml
|-- .env.example
|-- .github/workflows/ci.yml
|-- gradle/
|   |-- libs.versions.toml
|   `-- wrapper/
|-- docs/
|-- taskforge-core/
|   `-- shared contracts and model types (plain Java library)
|-- taskforge-api/
|   `-- independently startable Spring Boot API
`-- taskforge-worker/
    `-- independently startable Spring Boot worker
```

Dependency direction:

```text
taskforge-api ----+
                  +--> taskforge-core
taskforge-worker -+
```

`taskforge-core` depends on neither application module. The `frontend` module
will be added in a later milestone.

## Current implementation status

Implemented in M1:

- Gradle multi-module build for `taskforge-core`, `taskforge-api` and
  `taskforge-worker`, with the Gradle Wrapper and version catalog.
- Approved core enums: `JobType`, `ScheduleKind` and `RunState`.
- API Spring Boot application with `GET /api/health`.
- Health service that checks a real database connection via
  `Connection.isValid(2)`.
- Worker Spring Boot application that starts and logs that polling/execution
  are not yet implemented.
- Environment-variable PostgreSQL configuration and a local Compose service
  for PostgreSQL.
- Unit and MockMvc tests for the API health endpoint and core enums.
- GitHub Actions workflow running `./gradlew build --no-daemon` on pushes and
  pull requests to `main`.

Not implemented yet:

- Business entities or Flyway migrations.
- Authentication, job CRUD, scheduling, polling, job execution, retries or
  run history.
- React frontend and production Dockerfiles.

## Prerequisites

- JDK 21
- Docker with Docker Compose for local PostgreSQL
- No separate Gradle installation is required; use the wrapper

## Quick start

### 1. Configure the local environment

```powershell
Copy-Item .env.example .env
```

Edit `.env` and set a local password. Set both `POSTGRES_PASSWORD` and
`TASKFORGE_DB_PASSWORD` to the same value. `.env` is gitignored; never commit
real credentials.

| Variable | Purpose | Default |
|---|---|---|
| `POSTGRES_DB` | Database created by the Compose container | `taskforge` |
| `POSTGRES_USER` | Database user created by Compose | `taskforge` |
| `POSTGRES_PASSWORD` | Required password for the Compose container | none |
| `POSTGRES_PORT` | Host port mapped to PostgreSQL | `5432` |
| `TASKFORGE_DB_URL` | JDBC URL used by API and worker | `jdbc:postgresql://localhost:5432/taskforge` |
| `TASKFORGE_DB_USERNAME` | Database username for API and worker | `taskforge` |
| `TASKFORGE_DB_PASSWORD` | Database password for API and worker | empty |
| `TASKFORGE_CORS_ALLOWED_ORIGINS` | Comma-separated frontend origins allowed to call the API (never `*`) | `http://localhost:5173` |
| `API_PORT` | API HTTP port | `8080` |
| `WORKER_PORT` | Worker HTTP port | `8081` |

If `POSTGRES_PORT` is changed, update the port in `TASKFORGE_DB_URL` too.

### 2. Start PostgreSQL

```powershell
docker compose up -d postgres
docker compose ps
```

### 3. Run the API

PowerShell:

```powershell
$env:TASKFORGE_DB_PASSWORD = "your-local-password"
.\gradlew.bat :taskforge-api:bootRun
```

Unix shell:

```bash
TASKFORGE_DB_PASSWORD=your-local-password ./gradlew :taskforge-api:bootRun
```

The API starts at `http://localhost:8080`.

### 4. Verify the health endpoint

PowerShell:

```powershell
Invoke-RestMethod http://localhost:8080/api/health | ConvertTo-Json
```

`curl`:

```bash
curl http://localhost:8080/api/health
```

Healthy response (`HTTP 200`):

```json
{
  "status": "UP",
  "database": "UP",
  "timestamp": "2026-12-18T10:15:30Z"
}
```

If the database connection is invalid or unavailable, the endpoint returns
`HTTP 503` with `status` and `database` set to `DOWN`.

### 5. Run the worker

PowerShell:

```powershell
$env:TASKFORGE_DB_PASSWORD = "your-local-password"
.\gradlew.bat :taskforge-worker:bootRun
```

The worker starts independently on port `8081`. M1 does not poll or execute
jobs yet.

## Build and tests

```powershell
.\gradlew.bat build
```

Unix shell:

```bash
./gradlew build
```

Test-only run:

```powershell
.\gradlew.bat test
```

### Frontend

The `frontend` folder is the plain React (JavaScript/JSX) UI. In a second
terminal, with PostgreSQL, the API and at least one worker running:

```powershell
cd frontend
npm ci
npm run dev
```

Vite serves the UI at `http://localhost:5173`, which is the default allowed
CORS origin. The API base URL comes from `VITE_API_BASE_URL` (default
`http://localhost:8080`). Other commands:

```powershell
npm test          # Vitest component tests
npm run build     # production bundle in frontend/dist
npm run test:e2e  # Playwright browser suite (needs a running stack and E2E_* env vars)
```

`scripts/verify-session-f.ps1` starts an isolated stack and runs the Playwright
journey end to end.

### Current verification status

- **Clean build and tests (2026-12-19):**
  `.\gradlew.bat clean build --no-daemon` succeeded on Spring Boot 4.1.3 with
  Gradle 9.5.1. All 9 tests passed: 5 API tests (2 MVC, 3 service), 4 core
  enum tests, and 0 failures, errors, or skipped tests.
- **PostgreSQL:** the real PostgreSQL 17.12 Compose container is healthy and
  accepts connections as `taskforge` to database `taskforge`; `pg_isready`
  reports `accepting connections`.
- **API runtime:** the built API JAR started independently on port 8080 and
  connected through Hikari/Flyway to PostgreSQL. `GET /api/health` returned
  HTTP 200 with status `UP` and database `UP`.
- **Database-down behaviour:** while the API stayed running, stopping only
  PostgreSQL produced HTTP 503 with status `DOWN` and database `DOWN` from
  `curl.exe`.
  Restarting PostgreSQL restored HTTP 200 with both statuses `UP`.
- **Worker runtime:** the built worker JAR started independently on port 8081
  while the API remained running, connected to PostgreSQL, and logged that job
  polling and execution are not implemented in M1.
- **CI:** the GitHub Actions workflow is present but has not run because
  nothing has been pushed yet.

To stop local PostgreSQL:

```powershell
docker compose down
```

Add `-v` only when you also intend to delete the local database volume.

## Architecture overview

```text
frontend (React + JSX, later) --HTTPS/JWT--> taskforge-api --+
                                                   |        |
                                                   v        v
                                            taskforge-core (shared contracts,
                                            later domain/repositories)
                                                   ^        ^
                                                   |        |
                              taskforge-worker (N copies) --+
                                                   |
                                               PostgreSQL
```

- `taskforge-api`: authentication, job management, run history, and later the
  scheduler tick that turns due jobs into `PENDING` runs.
- `taskforge-core`: shared enums/contracts now; later domain model,
  repositories, claim/fence/reaper queries, `JobHandler`, allow-list and
  secret-redaction policies.
- `taskforge-worker`: later runs heartbeats, claims due runs with
  `FOR UPDATE SKIP LOCKED`, executes handlers, renews leases, and stores
  results and logs.
- `frontend`: later provides job management and monitoring.

Execution is **at-least-once**: crashes and lease expiry can cause a handler to
run more than once, so handlers must be idempotent. The full design is in
`docs/ARCHITECTURE.md`.

## Documentation

| Document | What it covers |
|---|---|
| `AGENTS.md` | Permanent working rules, approved stack and fixed decisions |
| `docs/ARCHITECTURE.md` | Components, lifecycles, state machine, database design, failure handling, security and open proposals |
| `docs/ROADMAP.md` | Milestones M0-M11 with concrete done tests |
| `docs/REFERENCE_STUDY.md` | Historical study of XXL-JOB and TaskForge's licensing boundaries |
| `docs/LEARNING_NOTES.md` | Permanent, milestone-by-milestone learning record |

## Reference and licensing

The design was informed by studying
[XXL-JOB](https://github.com/xuxueli/xxl-job) (Copyright (c) 2015-present,
xuxueli; licensed **GPL-3.0**). XXL-JOB is an architectural learning reference
only. TaskForge does not copy, translate, port or adapt XXL-JOB code, SQL or
documentation, does not vendor it, and does not depend on it. See
`docs/REFERENCE_STUDY.md` for the full analysis.

TaskForge's own license has not been chosen yet.

## Roadmap in one line

M1 foundation -> M2 database and core -> M3 auth and job API -> M4 scheduler
tick -> M5 worker claim/lease/fencing -> M6 retries and timeouts -> M7 history
and logs API -> M8 handlers and allow-list -> M9 frontend -> M10 Compose/CI
release gate (first usable version) -> M11 optional AI diagnosis.
