# Visual Memory — Architecture

> **Status: APPROVED (2026-12-20).**
> Approved in principle as the target architecture. Implementation proceeds phase by phase (Section 15), one small approved step at a time.
> Changing an approved decision requires approval.
> Open decisions are listed in [Section 16](#16-open-decisions). [Section 17](#17-long-term-direction) is long-term direction, not part of the approved implementation plan.
>
> **Implementation status (as of 2026-12-31).** The step-by-step record is in [PROCESS.md](PROCESS.md).
> - **Phase 0: complete**, committed and green in GitHub Actions.
> - **Phase 1, steps 1.1 to 1.9: complete**, committed and green in GitHub Actions (latest commit `52f078e`): the `core` schema migrations, the domain model, persistence, local file storage, upload validation, the upload service, the upload endpoint (Section 11.5), the catalog endpoints `GET /api/v1/videos` and `GET /api/v1/videos/{id}` (Section 11.6) and the content endpoint `GET` and `HEAD /api/v1/videos/{id}/content` with HTTP Range (Sections 8.1 and 11.7).
> - **Phase 1, step 1.10: complete**, committed and green in GitHub Actions (latest commit `280cdc2`): the final verification, plus the backend's JSON logs and `X-Request-ID` (Section 14.2).
> - **Phase 1, step 1.11 (web frontend): approved on 2026-12-26, implemented.** Its design is in [FRONTEND.md](FRONTEND.md). Steps 1.12 and 1.13 (Sections 11.8, 11.10 and 11.11) followed. Committed and green in GitHub Actions (`23220d2`). **Phase 1 is complete.**
> - **Phase 2: in progress** (plan approved on 2026-12-27). Built: steps 2.1 to 2.12c, the ai-service's side up to the analysis without real models, its results in PostgreSQL, the search index with its segments, and the way to vectors of text (Sections 5.4, 5.5, 6.2 to 6.6 and 11.9); and step 2.13, the backend's client that asks about jobs (Section 11.2) and the service that takes over a thumbnail (Section 11.9). Before step 2.14, the security and reliability work: files without a video (Section 10.5), limits for uploads (Sections 10.6 and 11.3), and decoding in containers (Sections 6.2 and 6.7). Not built: what calls the client by itself, and the frontend. Its 22 steps are in [PROCESS.md](PROCESS.md#phase-2--background-processing-and-indexing); the decisions made with it are in Section 5.7.
> - **Phases 3 to 7: not started.** The ai-service skeleton and its health checks were delivered early, in Phase 0. Everything else this document says about them is design.

## Table of Contents

1. [Goals and Constraints](#1-goals-and-constraints)
2. [System Architecture and Service Boundaries](#2-system-architecture-and-service-boundaries)
3. [Java Backend — Layered Architecture](#3-java-backend--layered-architecture)
4. [Python AI Service — Architecture](#4-python-ai-service--architecture)
5. [Reliable Job Submission and Processing](#5-reliable-job-submission-and-processing)
6. [Video Ingestion and Indexing Pipeline](#6-video-ingestion-and-indexing-pipeline)
7. [Multimodal RAG and Search Pipeline](#7-multimodal-rag-and-search-pipeline)
8. [Video Playback and Demo Player](#8-video-playback-and-demo-player)
9. [Offline Neural Network Training and Inference](#9-offline-neural-network-training-and-inference)
10. [Database Ownership and File Storage](#10-database-ownership-and-file-storage)
11. [REST API Communication](#11-rest-api-communication)
12. [Gradual Introduction of RabbitMQ](#12-gradual-introduction-of-rabbitmq)
13. [Development and Testing Environments](#13-development-and-testing-environments)
14. [Error Handling and Observability](#14-error-handling-and-observability)
15. [Delivery Phases](#15-delivery-phases)
16. [Open Decisions](#16-open-decisions)
17. [Long-Term Direction](#17-long-term-direction)

---

## 1. Goals and Constraints

**Goal:** given a natural-language query (e.g. *"the slide that says 'Quarterly Results'"* or *"the moment the speaker draws a diagram on the whiteboard"*), return the specific video **moments** (video ID + start/end timestamps + a playable URL) that match, using **visual, speech and on-screen text (OCR)** signals, optionally with an agentic RAG answer that cites those moments.

**Constraints:**

- Start with **two services**. Add more only when a concrete need appears.
- Simple and maintainable before clever. No speculative abstractions.
- A **measurable retrieval baseline** exists before any custom model is trained. No invented numbers.
- No secrets, private datasets, large videos or model weights in git.
- Runs on a single developer machine with Docker. No paid cloud resources.
- Background jobs must survive restarts of either service **without** a message broker in the early phases.

**Non-goals (for now):** user accounts and auth beyond a basic placeholder, multi-tenant isolation, horizontal scaling, live streaming, adaptive bitrate (HLS/DASH), transcoding, and a production UI. A **minimal demo player** is in scope (Section 8).

**Long-term direction:** the product is meant to grow beyond these phases, and some of the constraints and non-goals above would change later. That direction is recorded in [Section 17](#17-long-term-direction) and in [PRODUCT.md](PRODUCT.md). It does not change the goal, the constraints or the non-goals of the approved phases.

**Exception approved on 2026-12-26:** a web frontend for the capabilities the backend already has (Phase 1, step 1.11). It runs locally, like the rest of the system. The other non-goals stay.

---

## 2. System Architecture and Service Boundaries

### 2.1 Services

| Service | Stack | Responsibility | Does NOT do |
|---------|-------|----------------|-------------|
| **backend** | Java 21, Spring Boot, Maven Wrapper | Public REST API. Video catalog (metadata, lifecycle). Uploads, file storage and **video playback (HTTP Range)**. **Durable ingestion jobs** and the background dispatcher that submits them to the AI service. Forwards search requests and shapes responses (adds playback URLs). Serves the static demo player. | Feature extraction, OCR, embeddings, ML, LLM calls |
| **ai-service** | Python 3.11, FastAPI, PyTorch, LangGraph | Durable intake of indexing jobs, video analysis (frames, speech, **OCR**), embeddings, vector/text retrieval, agentic RAG, moment-retrieval model inference. | Public API, video catalog, uploads, playback |

**Rule of thumb for the boundary:** anything that needs PyTorch, a model, or an LLM lives in `ai-service`. Anything about the *business state* of a video (does it exist, what is its status, how is it played) lives in `backend`.

Offline training code lives in `ai-service/training/` as a separate **package**, not a separate service. It is run as a CLI, never as a server.

### 2.2 System Context

```mermaid
flowchart LR
    client["Client<br/>curl / demo player"]

    subgraph monorepo["Visual Memory - Docker Compose"]
        backend["backend<br/>Java 21 · Spring Boot<br/>public REST API<br/>job dispatcher · playback"]
        ai["ai-service<br/>Python 3.11 · FastAPI<br/>job worker · PyTorch · LangGraph"]
        db[("PostgreSQL + pgvector<br/>schema: core<br/>schema: retrieval")]
        files[/"Video file storage<br/>local volume"/]
    end

    llm["LLM provider<br/>external, TBD"]

    client -->|"REST /api/v1"| backend
    client -->|"GET video content<br/>HTTP Range"| backend
    backend -->|"internal REST /v1"| ai
    backend -->|"read/write: core"| db
    ai -->|"read/write: retrieval"| db
    backend -->|"write + stream"| files
    ai -->|"read-only"| files
    ai -.->|"agentic mode only"| llm
```

### 2.3 Why two services and not more

- Java and Python have different strengths: Spring Boot for a robust, typed API and business logic; Python for the ML ecosystem.
- Splitting further (separate "embedding", "OCR", "search", "agent" or "streaming" services) would add network hops, deployments and failure modes without a real benefit at this scale.
- Inside `ai-service`, modules are kept separate so a later split is possible **if** needed (e.g. GPU workers scaled independently).

---

## 3. Java Backend — Layered Architecture

### 3.1 Layers

Package-by-feature at the top level, layered inside each feature. Dependencies point **inward** only.

```mermaid
flowchart TB
    api["api<br/>REST controllers, request/response DTOs,<br/>validation, exception → Problem Details"]
    app["application<br/>use cases / services, scheduled dispatcher,<br/>transactions, orchestration"]
    domain["domain<br/>entities, value objects, enums,<br/>ports - interfaces"]
    infra["infrastructure<br/>JPA repositories, AI service HTTP client,<br/>file storage adapter, config"]

    api --> app
    app --> domain
    infra -->|"implements ports"| domain
```

| Layer | Contains | Depends on |
|-------|----------|-----------|
| `api` | `@RestController`s, DTOs (Java `record`s), Bean Validation, `@RestControllerAdvice` | `application` |
| `application` | Use-case services (`UploadVideoService`, `SearchService`), the `IngestionDispatcher` and `IngestionStatusPoller` (scheduled), transaction boundaries; ports whose signatures need Spring types (`VideoFileStorage`, see 10.2) | `domain` |
| `domain` | `Video`, `IngestionJob`, `JobStatus`, retry policy, ports such as `VideoRepository`, `IngestionJobRepository`, `AiIndexingClient` | nothing framework-specific |
| `infrastructure` | Spring Data JPA adapters, `RestClient`-based AI client, local file storage adapter, Flyway migrations | `domain` |

**Dependency injection:** constructor injection only (no field `@Autowired`). Ports are interfaces in `domain`, so `application` can be unit-tested with fakes and infrastructure can be swapped (e.g. local disk → S3-compatible storage).

**Time is injected** (`java.time.Clock`) so retry/backoff logic is testable without sleeping.

**Pragmatism note:** a port is introduced only where there is a real seam (external system, storage, another service). Simple CRUD reads do not need extra interfaces.

### 3.2 Build tool

**Maven, via the Maven Wrapper** (`./mvnw`). The wrapper script and `.mvn/wrapper/maven-wrapper.properties` are committed, so everyone builds with the same Maven version without installing it. The properties file also pins the SHA-256 of the Maven `.zip`, which the wrapper checks when it downloads Maven; a Maven already in `~/.m2/wrapper` is not checked again. Dependency versions are managed by the Spring Boot parent BOM; plugin versions are pinned explicitly. *Status after Phase 1:* `pom.xml` declares no plugin version; the Spring Boot parent's plugin management pins them.

### 3.3 Proposed package layout

```
backend/
├── mvnw, mvnw.cmd, .mvn/wrapper/
├── pom.xml
└── src/main/
    ├── resources/static/       demo player (index.html, player.js)
    └── java/dev/visualmemory/
        ├── VisualMemoryApplication.java
        ├── video/
        │   ├── api/            VideoController, VideoContentController, VideoResponse
        │   ├── application/    VideoService, UploadVideoService, VideoContentService,
        │   │                   VideoThumbnailService, VideoThumbnailRepository (port),
        │   │                   VideoFileStorage (port), VideoStorageException and subclasses,
        │   │                   VideoUploadValidator, VideoFormatDetector, VideoUploadRejectedException
        │   ├── domain/         Video, VideoId, VideoTitle, StorageKey, VideoFormat, VideoStatus,
        │   │                   VideoRepository
        │   └── infrastructure/ JpaVideoRepository, VideoJpaEntity, VideoMapper, LocalVideoFileStorage,
        │                       VideoStorageProperties, VideoStorageConfiguration,
        │                       VideoUploadProperties, VideoUploadConfiguration
        ├── ingestion/
        │   ├── application/    IngestionDispatcher, IngestionStatusPoller
        │   ├── domain/         IngestionJob, JobId, JobStatus, RetryPolicy,
        │   │                   IngestionJobRepository, AiIndexingClient (ports)
        │   └── infrastructure/ JpaIngestionJobRepository, IngestionJobJpaEntity, IngestionJobMapper,
        │                       HttpAiIndexingClient
        ├── search/
        │   ├── api/            SearchController, SearchRequest, SearchResponse, MomentDto
        │   ├── application/    SearchService (adds playback URLs)
        │   ├── domain/         Moment, AiSearchClient (port)
        │   └── infrastructure/ HttpAiSearchClient
        ├── aiservice/          internal ai-service API: AiServiceClient (health) and AiServiceJobClient
        │   │                   (ports), their DTOs, AiServiceException hierarchy
        │   ├── infrastructure/ AiServiceProperties, AiServiceClientConfiguration (bounded RestClient),
        │   │                   AiServiceHttp (sends, closes, reports failures), AiServiceResponse (bounded
        │   │                   reading), AiServiceResponseValidator, one HTTP client for each port
        │   └── health/         AiServiceHealthIndicator ("aiService" component)
        └── shared/
            ├── error/          GlobalExceptionHandler, domain exceptions
            └── config/         properties, scheduling, HTTP client, correlation ID filter
```

(The base package name is a placeholder — see Open Decisions.)

**What Phase 1 actually built (note added 2026-12-22, step 1.10).** The layout above is the proposal and is unchanged; the code differs from it as follows:
- The main class is `BackendApplication`.
- `video.api` has one controller per use case (`VideoUploadController`, `VideoCatalogController`, `VideoContentController`) with their request parsing and response records, and two exception handlers. `video.application` has `VideoCatalogService` rather than a `VideoService`.
- The shared API code is in `shared.api` (`GlobalExceptionHandler`, `ProblemErrorController`, `ApiProblem`, `ServerErrorLog`, `DatabaseFailures`, `MultipartFailures`, `AbortedResponseFilter`), not `shared.error`. The request identifier filter (`RequestIdFilter`, Section 14.2) is in `shared.api` as well, not in `config`.
- The repositories use JPA's `EntityManager` directly, not Spring Data repositories, and input is validated by the API's own code with fixed problem texts (Sections 11.5 to 11.7); Bean Validation is used only for configuration properties.
- `ingestion` has only its `domain` and `infrastructure` packages; the dispatcher, the `search` package and the demo player (`resources/static`) belong to later phases.

---

## 4. Python AI Service — Architecture

### 4.1 Modules

```mermaid
flowchart TB
    subgraph api_layer["api - FastAPI routers"]
        r_index["/v1/index-jobs"]
        r_search["/v1/search"]
        r_health["/health"]
    end

    subgraph jobs_layer["jobs"]
        intake["job intake<br/>persist, then 202"]
        worker["job worker<br/>claim, run, record result"]
    end

    subgraph core_logic["application logic"]
        indexing["indexing<br/>pipeline steps"]
        retrieval["retrieval<br/>vector + full-text + fusion"]
        agent["agent<br/>LangGraph graph"]
    end

    subgraph ml["ml"]
        encoders["encoders<br/>image/text embedding"]
        asr["asr<br/>speech-to-text"]
        ocr["ocr<br/>on-screen text"]
        moment["moment_model<br/>custom NN inference - later"]
    end

    repos["repositories<br/>SQL over 'retrieval' schema"]
    corecfg["core<br/>settings, logging, errors"]

    r_index --> intake
    intake --> repos
    worker --> repos
    worker --> indexing
    r_search --> retrieval
    r_search --> agent
    agent --> retrieval
    indexing --> encoders
    indexing --> asr
    indexing --> ocr
    indexing --> repos
    retrieval --> encoders
    retrieval --> repos
    retrieval -.-> moment
```

### 4.2 Proposed layout

```
ai-service/
├── app/
│   ├── main.py              FastAPI app factory; starts and stops the worker (later: loads the models)
│   ├── api/                 routers + Pydantic request/response schemas
│   ├── core/                settings (pydantic-settings), logging, error types
│   ├── db/                  engine factory, declarative base and tables (schema 'retrieval'), readiness probe, Alembic options
│   ├── jobs/                the job and its rules, accepting and reading jobs, worker loop with recovery, single-worker lock
│   ├── indexing/            pipeline orchestration + one or a few modules per step
│   ├── decoding/            ffprobe and ffmpeg in containers, and taking over their files (Section 6.7)
│   ├── retrieval/           query encoding, vector search, full-text search, fusion
│   ├── agent/               LangGraph state, nodes, tools, graph builder
│   ├── ml/                  encoder / ASR / OCR / moment-model wrappers behind Protocols
│   └── repositories/        DB access for the 'retrieval' schema (retrieval/ and agent/ do not exist yet; ml/ has the contracts and checks, and no model)
├── alembic/ + alembic.ini   migrations for the 'retrieval' schema only (no URL stored in alembic.ini)
├── training/                offline training & evaluation package (CLI only)
├── tests/
└── pyproject.toml + lockfile
```

### 4.3 Design principles

- **Protocols for model wrappers** (`typing.Protocol`): `ImageEncoder`, `TextEncoder`, `SpeechRecognizer`, `TextDetector` (OCR). Tests use tiny fakes. *Changed in step 2.11:* a real model is loaded when it is first needed, and not at startup (Section 6.4).
- **Dependency injection** via FastAPI `Depends` and explicit constructor arguments — no global singletons other than the app-scoped model registry created in `lifespan`.
- **The worker loop runs inside the ai-service process** (started in `lifespan`), in a thread of its own so the API stays responsive (*changed in step 2.11:* no thread pool, Section 6.4). Exactly one worker in the MVP (Section 5.5); leases allow more later (Section 5.6).
- **Full type hints**, checked with a type checker in CI (tool TBD).
- **Synchronous database access** (SQLAlchemy 2 + psycopg 3, connection pool with bounded connect, acquisition and statement timeouts). The work is CPU/GPU-bound, FastAPI runs `def` endpoints in a thread pool, and Alembic is synchronous; psycopg 3 leaves room for async later if a real need appears. The pooled engine is created only by code that needs it: today only Alembic. The application gets one when its first repository is added. Readiness never uses the pool (Section 11.4). *Status after Phase 1:* the only pool, Alembic's, has connect and acquisition timeouts but no statement timeout; the application's pool gets one when it is added (Section 11.4, and M4 in PROCESS.md). *Phase 2, step 2.3:* the application's engine (`create_application_engine`) has a statement timeout, `DB_STATEMENT_TIMEOUT_MS`, 5 s by default; migrations have none.
- **Schema changes only through explicit Alembic migrations**, run as a separate command — never on application startup and never via SQLAlchemy `create_all`. Migrations connect with `search_path=public` so autogenerate always sees `retrieval` by its explicit name and reflects no other schema.
- **Run command:** `uvicorn app.main:create_app --factory` — importing the app module never reads the environment.
- **Serving code never imports training code.** Training may import shared feature-extraction code from `app/ml`, so features at training and inference time are computed identically.

---

## 5. Reliable Job Submission and Processing

**Problem:** an upload must lead to an indexed video even if either service crashes or restarts at any moment, a network call fails, or a request is sent twice — and without a message broker yet.

**Approach:** both sides keep job state in **their own database tables**; every hand-off is **persist first, then act**; and **idempotency** makes every retry safe, so a retry can never create a duplicate effect.

Reliability is delivered in two levels:

- **MVP (Phase 2):** persisted jobs, a recoverable dispatcher with retries, idempotent intake and idempotent results, a **single** ai-service worker with startup recovery. Sections 5.1–5.5.
- **Incremental improvements (later, when a real need appears):** multi-worker leases, heartbeats and fencing. Section 5.6.

### MVP guarantees

| Guarantee | How |
|-----------|-----|
| No lost jobs on the backend side | The ingestion job is committed (`PENDING`) in the same transaction as the video row, **before** any call to ai-service. |
| Failed submissions are retried | A scheduled **dispatcher** claims due `PENDING` jobs, submits them, and on failure schedules the next attempt with exponential backoff. |
| Retries never duplicate effects | `jobId` (UUID created by backend) is the **idempotency key** end to end: primary key of `core.ingestion_jobs` and of `retrieval.index_jobs`; intake uses `ON CONFLICT DO NOTHING`; state updates are conditional on the expected current state; a search index is built once for each identity, in one transaction, and published in the one that ends the job (Section 6.5). |
| No lost jobs on the ai-service side | ai-service **commits** the job row before returning `202 Accepted`. If the commit fails, it returns an error and backend retries. |
| Recovery after restarts | Backend: a `PENDING` job whose claim timed out becomes due again; `SUBMITTED`/`PROCESSING` jobs are polled again. ai-service: on startup, jobs left `RUNNING` by the previous process are reset to `QUEUED`. |
| No parallel processing of a job, and no duplicate results | Exactly **one** worker loop runs (one ai-service process); claims are persisted atomically. If a crash causes a job to be processed again, idempotent output makes the rerun harmless. |

### 5.1 Core rule: short transactions, persisted claims

- `FOR UPDATE SKIP LOCKED` protects claiming **only while the claiming transaction is open**: it locks the selected rows and makes concurrent claimers skip them. On commit, the locks are released.
- Therefore the claim must be **persisted in the row** (a state or timestamp change) **in the same transaction, before commit**. Otherwise, the moment the lock is released, another claimer could pick the same job.
- **Never hold a database transaction open during an HTTP request** (or a long pipeline run). It would keep locks and a pooled connection busy for seconds or minutes, block other work, and still could not make the remote call atomic.

Every background operation follows the same three-step pattern:

```mermaid
sequenceDiagram
    autonumber
    participant W as Dispatcher / worker
    participant DB as PostgreSQL
    participant X as External work<br/>(HTTP call or pipeline)

    W->>DB: TX1 BEGIN · SELECT … FOR UPDATE SKIP LOCKED
    W->>DB: UPDATE row = persisted claim
    W->>DB: COMMIT (locks released, claim survives)
    Note over W,X: no transaction open
    W->>X: do the slow work
    X-->>W: outcome
    W->>DB: TX2 BEGIN · conditional UPDATE with outcome · COMMIT
```

*Spring note:* the claim and the outcome are two separate `@Transactional` methods on a dedicated bean; the dispatcher cycle that calls them, including the HTTP call, is **not** transactional.

### 5.2 Backend job lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING: upload committed
    PENDING --> PENDING: claimed - next_attempt_at pushed forward
    PENDING --> SUBMITTED: ai-service returned 202
    PENDING --> PENDING: retryable failure,<br/>attempts < max,<br/>next_attempt_at = now + backoff
    PENDING --> FAILED: non-retryable failure<br/>OR attempts == max
    SUBMITTED --> PROCESSING: poll - status RUNNING
    SUBMITTED --> PENDING: poll - 404 job unknown,<br/>resubmit
    PROCESSING --> SUCCEEDED: poll - SUCCEEDED
    PROCESSING --> FAILED: poll - FAILED
    PROCESSING --> PENDING: poll - 404 job unknown,<br/>resubmit
    SUCCEEDED --> [*]
    FAILED --> [*]
```

- **Retryable** submission errors: connection errors, timeouts, `5xx`, `503`. **Non-retryable**: `4xx` validation errors (`400`, `409` payload mismatch) → `FAILED` immediately with the error recorded.
- **Backoff:** exponential with jitter and a cap (values configurable; defaults decided at implementation).
- A temporarily unreachable ai-service during **polling** does not change job state; the poller tries again next cycle.
- The video's status mirrors its latest job (`PROCESSING` → `INDEXED` / `FAILED`). Allowed video transitions: `UPLOADED → PROCESSING`, `UPLOADED → FAILED` (the job failed before processing started: a non-retryable submission error or no attempts left), `PROCESSING → INDEXED`, `PROCESSING → FAILED`. `INDEXED` and `FAILED` are final until re-indexing is designed. *Approved on 2026-12-27, not built: processing a video again, Section 5.7.*
- In code, `JobStatus` and `VideoStatus` hold these transition tables. The job operations (claim, submit, retry, fail) are written in Phase 2 with the dispatcher and the retry policy, and must go through `JobStatus`.

### 5.3 Dispatcher

**TX1 — claim and persist the claim (milliseconds):**

```sql
WITH due AS (
    SELECT id FROM core.ingestion_jobs
    WHERE status = 'PENDING' AND next_attempt_at <= now()
    ORDER BY next_attempt_at
    LIMIT :batch
    FOR UPDATE SKIP LOCKED
)
UPDATE core.ingestion_jobs j
SET submit_attempts = j.submit_attempts + 1,
    next_attempt_at = now() + :claim_timeout,   -- the persisted claim
    updated_at      = now()
FROM due
WHERE j.id = due.id
RETURNING j.id, j.video_id, j.submit_attempts;
-- COMMIT
```

Pushing `next_attempt_at` forward **is** the claim: after commit the row lock is gone, but the job is not due again until `claim_timeout` passes. `claim_timeout` must be longer than the HTTP timeout. If the backend crashes during the HTTP call, the job simply becomes due again later — no separate recovery code is needed.

**No transaction — HTTP call:** `POST /v1/index-jobs {jobId, videoId, storageKey}` with explicit connect/read timeouts.

**TX2 — record the outcome (conditional):**

| Outcome | Update |
|---------|--------|
| `202 Accepted` | `status = 'SUBMITTED', submitted_at = now() WHERE id = :id AND status = 'PENDING'` |
| Retryable error, attempts < max | `next_attempt_at = now() + backoff(submit_attempts), last_error = … WHERE id = :id AND status = 'PENDING'` |
| Non-retryable error, or attempts == max | `status = 'FAILED', last_error = … WHERE id = :id AND status = 'PENDING'` |

If the backend crashes **after** ai-service accepted a job but **before** TX2, the job is still `PENDING` and is submitted again later; ai-service's idempotent intake returns the existing job instead of creating a second one.

### 5.4 ai-service intake

```sql
INSERT INTO retrieval.index_jobs (id, video_id, storage_key, status, created_at)
VALUES (:job_id, :video_id, :storage_key, 'QUEUED', now())
ON CONFLICT (id) DO NOTHING;
-- COMMIT, then respond
```

- `202` is returned **only after the commit**, with the job's current state.
- Row already existed with the **same** payload → `202` with the existing state (idempotent retry, no new work).
- Row existed with a **different** `video_id`/`storage_key` → `409 Conflict` (a bug, not a retry).

### 5.5 ai-service worker (MVP: single worker)

*Built in Phase 2, steps 2.5 and 2.6 (`app/jobs/worker.py`); the pipeline is still empty.*

**Constraint:** exactly one worker loop in exactly one ai-service process (one Uvicorn worker). This is a documented, configured constraint — the startup recovery below is only correct under it. `SingleWorkerLock` enforces it **on one host only; it is not a distributed lock**:

- The service locks a file named after its database before the worker starts, and a second service with a worker does not start. It keeps the lock until the worker has stopped, or, if a job outlives the shutdown, until the process ends. The operating system releases it then, also after a crash.
- The file is in `WORKER_LOCK_DIR` (default `~/.local/state/visual-memory`), not in a temporary directory: the system cleans those, and once the file is deleted a second worker can start.
- It does not see a worker on another computer, in another container, or of another user or setting of `WORKER_LOCK_DIR`. More than one host needs the leases of Section 5.6.

**TX1 — claim and persist the claim:**

```sql
UPDATE retrieval.index_jobs
SET status = 'RUNNING', attempts = attempts + 1,
    started_at = now(), current_step = 'probe'
WHERE id = (
    SELECT id FROM retrieval.index_jobs
    WHERE status = 'QUEUED'
    ORDER BY created_at
    LIMIT 1
    FOR UPDATE SKIP LOCKED
)
RETURNING *;
-- COMMIT
```

**No transaction — run the pipeline.** Progress (`current_step`) is written in separate, tiny transactions.

**TX2 — publish and finish (one transaction; *changed in step 2.12b*):** make the job's search index the active one of the video, if the rules allow it (Section 6.5), and set `status = 'SUCCEEDED' WHERE id = :id AND status = 'RUNNING'`. The index was built before, in a transaction of its own; no earlier index is deleted. On a pipeline error: `status = 'FAILED'` with `current_step` and a sanitized `error_message`.

**Startup recovery:** before the worker loop starts, in one transaction:

- `RUNNING` jobs with `attempts < max` → `QUEUED` (the previous process died while running them).
- `RUNNING` jobs with `attempts >= max` → `FAILED` (protects against a video that always crashes the worker).

Safe because, with a single worker, any job still `RUNNING` at startup must be orphaned.

*As built in step 2.6:*

- **When.** Before the first job, and again after every database failure and every full memory outside of the processing itself. Recovery runs in the worker's own thread, between two jobs, so it can never touch a job that is being processed.
- **Attempts** (*changed in step 2.12a*). A job fails after `WORKER_MAX_ATTEMPTS` attempts in a row, 3 by default, in which not one new batch of an analysis was saved, or after `WORKER_MAX_TOTAL_ATTEMPTS` in all, 30 by default. So a long video that gets further each time is finished, and a mistake that makes useless progress for ever still ends. Parts of the visual evidence do not count as progress. Only a claim counts, never a recovery or a failed connection. If the connection breaks while a claim is committed and the claim was saved, it counts although nothing was processed. This is a known limitation: in the worst case a job fails with fewer real attempts than allowed. The other choice, not counting, could repeat a job without end.
- **An outcome that may not have been saved** is kept in memory and saved again when the database is back, so the video is not processed twice and a permanent failure is not tried again. The save is conditional on `RUNNING`, so repeating it changes nothing if the first try succeeded. If the process ends before that, the outcome is lost and the job is processed again.
- **At least once, not exactly once.** The processing of a video can run more than once: after a crash, or when the process ends before an outcome is saved. What is exactly one is the *result*: each transaction is conditional on the job's status, and saving the same results or the same index again changes nothing (idempotent persistence). So a step of the pipeline must have no lasting effect outside that transaction, or one that is safe to repeat.
- **An outcome that cannot be saved for another reason than an outage** (invalid data, a violated constraint, a defect in a query, a full memory) is dropped, because it would block the queue. The job is recovered, and fails when its attempts are used up. Only an outage is waited for without a limit: a lost connection, or a database that answers too slowly. *Limits:* a row of one job that another session keeps locked looks like an outage, and holds up the queue as long as the lock is there. And if recovery itself cannot save a job, nothing else is processed. Both need a lasting fault at a single row. While an index is *built*, every error of the database still counts as temporary, with the usual limits, because two jobs that build the same index can disturb each other.
- **An error while the index is published** (*corrected after step 2.12c*) belongs to this job. The publication is undone with a savepoint, and the same transaction saves how the attempt ended, so the job is never left running. A full memory, a lost connection and a query that takes too long count as temporary: the job is tried again after the usual delay and with the usual limits, and other jobs go first. Any other error is a defect, also a row that the database refuses: trying again would not help, so the job fails at once. The active index stays as it was in both cases. Before, an error that was not one of the database ended the worker while the health check still said that all was well, and a query that always took too long was repeated for ever and held up all other jobs.
- **A lost connection during the publication** costs one attempt, also if it is only noticed when the savepoint ends. If it is lost during the commit, the outcome is unknown and saved again as described above.
- **A defect of the worker itself,** outside of any job, ends the worker. Going on could repeat it for ever. The same happens if the memory is so full that not even this can be handled. The log says which error it was and where, never its text, and `GET /health/ready` answers `503` with `worker: DOWN`. Nothing starts the worker again: the service has to be restarted, and recovery then takes care of the job.

**Idempotent output** (*changed in step 2.12b*): an index has an identity, and the database allows each identity only once for a video. So processing the same job twice yields the same rows, never duplicates.

```mermaid
stateDiagram-v2
    [*] --> QUEUED: intake committed - 202
    QUEUED --> RUNNING: TX1 claim
    RUNNING --> SUCCEEDED: TX2 publish the index
    RUNNING --> FAILED: pipeline error
    RUNNING --> QUEUED: startup recovery,<br/>attempts < max
    RUNNING --> FAILED: startup recovery,<br/>attempts >= max
    SUCCEEDED --> [*]
    FAILED --> [*]
```

### 5.6 Incremental improvements (not in the MVP)

Added one at a time, with approval, only when the trigger is real:

| Improvement | Add when | What changes |
|-------------|----------|--------------|
| **Leases + heartbeat** | More than one worker or ai-service process, or jobs must recover without restarting the service | Add `lease_owner`, `lease_expires_at`. The claim sets a time-limited lease; the worker extends it periodically; the claim query also picks `RUNNING` jobs whose lease expired. Replaces the startup-reset recovery. |
| **Fencing** | Together with leases | Progress and result writes add `AND lease_owner = :worker_id`, so a stalled worker that lost its lease cannot overwrite the new owner's results. |
| **Starting a worker again that has ended, and noticing one that hangs** | The service runs unattended, or a real model hangs | Today `GET /health/ready` only says that the worker has ended, and a person restarts the service. A supervisor could do it by the same answer. A job that hangs needs a sign of life with a time, like the heartbeat above, because the thread is still alive. |
| **Stuck-job detection (backend)** | Jobs observed staying `PROCESSING` too long | Alert / mark jobs whose processing time exceeds a threshold. |
| **Message broker** | See Section 12 | Delivery via RabbitMQ; job tables, idempotency and state machines stay. |

The backend dispatcher already supports several instances (persisted claims + `SKIP LOCKED`); nothing extra is needed there.

Reference shape of the leased claim, for when it is introduced:

```sql
UPDATE retrieval.index_jobs
SET status = 'RUNNING', lease_owner = :worker_id,
    lease_expires_at = now() + :lease, attempts = attempts + 1
WHERE id = (
    SELECT id FROM retrieval.index_jobs
    WHERE status = 'QUEUED'
       OR (status = 'RUNNING' AND lease_expires_at < now())
    ORDER BY created_at
    LIMIT 1
    FOR UPDATE SKIP LOCKED
)
RETURNING *;
```

### 5.7 Decisions approved with the Phase 2 plan

> **Status: approved on 2026-12-27.** Built: `ffmpeg` and `ffprobe` as requirements (step 2.7). The other decisions concern the backend and the frontend and are not built. The details are settled in the step that builds each one. Where this section differs from Sections 5.2, 5.3 or 11.10, this section applies.

| Decision | Why |
|----------|-----|
| **A failed video can be processed again.** The user asks for it, the backend creates a **new** job for the video, and the video goes from `FAILED` back to `UPLOADED`. The states of a job do not change: `SUCCEEDED` and `FAILED` stay final. Phase 3 uses the same mechanism for videos that are already `INDEXED`. | Otherwise a failure is permanent, and videos processed with stand-ins could never get real results |
| **An ai-service that is switched off does not use up attempts.** When no connection can be made, the job stays `PENDING` and is tried again after a pause. Other retryable errors (a timeout, a `5xx`) still count towards the maximum. | Otherwise leaving the ai-service off for a while marks every waiting video as failed |
| **A job may finish between two polls.** The poller then sees `SUCCEEDED` or `FAILED` while the job is still `SUBMITTED`. It records both transitions, through `PROCESSING`, in one transaction. | The transition table stays as it is, and no job gets stuck |
| **Deleting a video does not wait for the ai-service.** The rows and the files are deleted as in Section 11.10. In the same transaction the backend records, in a small table, that the ai-service still has data of this video to remove, and repeats the request until it succeeds. (The files get a table of their own, Section 10.5.) | Deleting works while the ai-service is off, and no derived data is forgotten |
| **Stand-in results are not called "Ready".** Until Phase 3 the interface shows an `INDEXED` video as "Processed". | Nothing can be searched yet |
| **`ffmpeg` and `ffprobe` are system requirements** of the ai-service and of CI. *Since stage B only of the tests: the service uses the image of Section 6.7, and needs Docker.* | The Probe step, the thumbnail and the visual evidence need a media decoder |

---

## 6. Video Ingestion and Indexing Pipeline

### 6.1 End-to-end flow (Phase 1–2: REST + polling, DB-backed jobs)

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant B as backend API
    participant D as backend dispatcher/poller
    participant FS as File storage
    participant A as ai-service
    participant DB as PostgreSQL

    C->>B: POST /api/v1/videos (multipart)
    B->>B: validate type, size, duration limits
    B->>FS: store file → storage key
    B->>DB: TX: insert core.videos (UPLOADED)<br/>+ core.ingestion_jobs (PENDING)
    B-->>C: 201 Created {videoId, jobId, status}<br/>Location: /api/v1/videos/{videoId}

    D->>DB: TX1: claim due PENDING jobs (SKIP LOCKED)<br/>+ persist claim · COMMIT
    D->>A: POST /v1/index-jobs {jobId, videoId, storageKey}
    A->>DB: INSERT index_jobs ON CONFLICT DO NOTHING · COMMIT
    A-->>D: 202 Accepted {status: QUEUED}
    D->>DB: TX2: ingestion_jobs → SUBMITTED

    Note over A: worker: TX1 claim · COMMIT<br/>no transaction open while processing
    A->>FS: read video (read-only)
    A->>A: probe → thumbnail → visual evidence → segments →<br/>visual embed → OCR → ASR → text embed
    A->>DB: TX2: publish the search index<br/>+ index_jobs → SUCCEEDED

    loop poller, until terminal state
        D->>A: GET /v1/index-jobs/{jobId}
        A-->>D: {status, currentStep, error?}
    end
    D->>DB: ingestion_jobs → SUCCEEDED<br/>videos → INDEXED
    C->>B: GET /api/v1/videos/{videoId}
    B-->>C: {status: INDEXED, playbackUrl, ...}
```

### 6.2 Pipeline steps

| # | Step | Output | Notes |
|---|------|--------|-------|
| 1 | **Probe** | duration, fps, resolution, audio presence | via `ffprobe`; reject corrupt files early |
| 2 | **Segment** | list of `[start_ms, end_ms)` windows | start with **fixed windows** (a few seconds, with overlap). Shot-boundary detection is a later, measured improvement. |
| 3 | **Frames** | frames of the video, each with its `frame_ms` | sampled along the time of the video and not per segment (changed on 2026-12-27, Section 6.3); shared by steps 4 and 5 |
| 4 | **Visual embedding** | one vector per segment | image encoder (CLIP-family model, TBD), run once per frame; a segment's vector is the mean of the vectors of the frames in it |
| 5 | **OCR** | on-screen text per segment | text detection + recognition, once per sampled frame (engine TBD); a segment gets the lines of the frames in it. Results below a confidence threshold are dropped; identical lines repeated across frames of the same segment are de-duplicated. Each recognized line keeps its `frame_ms`, so the text is tied to the segment's time range. |
| 6 | **ASR** | timestamped transcript | speech-to-text model (TBD); skipped if no audio |
| 7 | **Text alignment + embedding** | per segment: transcript text + vector, OCR text + vector | transcript words are assigned to overlapping segments; OCR lines are assigned by the time of their frame. Both use the same text-embedding model. |
| 8 | **Persist** | a search index with its rows in `retrieval.segments` | single transaction per index; re-indexing builds another index beside the earlier one, and then publishes it (Section 6.5) |

Each step is a small class/function with a clear input/output, so it can be unit-tested and replaced independently. The job record stores the **current step**, so failures are diagnosable ("failed at OCR"). A step that fails fails the job; partial indexes are never written.

**Time limits (approved on 2026-12-27, built from step 2.7 on).** Every run of `ffprobe` or `ffmpeg` has its own configurable time limit; expensive operations get a limit that grows with the video's duration. When it passes, the program is ended, its resources are released and the job fails with a clear reason. There is no single limit for a whole job, because it would fail long but valid videos. Limits for the models are decided in Phase 3, after measuring them.

**The Probe step as built (Phase 2, step 2.7).** `app/indexing`: `external_program.py` runs a program safely, `video_files.py` finds the file, `video_probe.py` asks ffprobe, `packet_timeline.py` finds a duration that the file does not state, and `video_facts.py` holds the result and its limits.

*What is read.* Always: duration, and width and height as the viewer sees them. If the file states them: rotation, average and nominal frame rate, codecs, audio channels, languages and embedded subtitles. A missing or senseless optional value becomes "unknown" and never fails the video. Only `duration_ms` is saved, with the job, and returned as `durationMs`; the rest is used by the later steps. A video without sound is valid. A file without a picture stream is refused, and a cover picture is not a picture stream.

*What it does not prove.* ffprobe reads descriptions, not pictures. A video that is damaged in the middle passes this step and fails, if at all, when its pictures are decoded.

*Duration.* The file's own value, else that of its longest picture or sound stream, else a scan of all packets for the latest end. All times are on the file's own clock (Section 6.3). Packets without a usable time, or before zero, do not count.

| Limit | Value | Setting |
|-------|-------|---------|
| Reading the facts | 30 s | `FFPROBE_TIMEOUT_SECONDS` |
| Scan for the duration | 30 s + 1 s per 10 MB, at most 300 s | `FFPROBE_SCAN_MAX_SECONDS` (the maximum) |
| Duration | 12 hours | fixed |
| Picture | 8192 pixels per side and 35,389,440 in all (8192 x 4320) | fixed |
| ffprobe's answer | 1 MB, checked while it is read | fixed |
| One line of the scan | 200 bytes; only two numbers are kept, however long the scan | fixed |

| What happened | The job | Why |
|---------------|---------|-----|
| Damaged, not supported, no picture, over a limit, file missing | `FAILED`, after the whole file could be read once | Another attempt would end the same way |
| ffprobe passed its time limit, although the file could then be read | `FAILED` | The file is the reason. Trying again could block the single worker for up to three times the limit |
| Storage not available, disk or memory error, disk that hangs, ffprobe killed, not startable or without a proper answer | back to the queue, within the limits of Section 5.5; not before `retry_at`, 30 s later (`WORKER_RETRY_DELAY_SECONDS`) | Usually the computer. The time is saved with the job, so it holds after a restart, and other jobs go first |
| The service is shut down | back to the queue, and the attempt does not count. If that cannot be saved before the process ends, it counts | Not the video's fault |
| The service crashes | recovered at the next start; the attempt counts (Section 5.5) | It could be the video that caused the crash |

*Telling a damaged file from a failing disk.* ffprobe's exit code does not help: it is 1 for every error. Its error number (`-show_error`) is reliable only when the file cannot be opened. Checked with the real ffprobe 6.1.1 and a disk that fails after a given number of bytes: in the middle of an MP4 it answers "invalid data", as for a damaged file, and in the middle of a WebM it reports success with facts missing. So the whole file is read once by `/bin/cat` when the disk is in doubt: before a video is refused as damaged, without a picture or too slow to read, and after every scan. It is not read for an ordinary video, nor when ffprobe's facts already show that a limit is passed. What is read arrives in pieces of at most 64 KiB and is forgotten at once. The reading has the time limit of a scan and ends at a shutdown. If it fails, or passes its limit, the disk is the problem and the job is tried again. An answer that is not JSON (for example exit code 127, not enough memory to load ffprobe) is a problem of the computer too. *Not covered:* a disk that fails for a moment and works again when the file is read.

*Safety.* No shell; the program gets an argument list, an environment without the service's secrets, and a process group of its own, which is killed as a whole. What it may do with the file is described below. The path is resolved and must be inside the storage. Error texts of the program are discarded by the system (`/dev/null`), so they need no limit of their own; the only exception is the first look of ffprobe, described below. Reasons shown to the user are fixed texts. *Since stage B* all of this happens in a container of its own (Section 6.7), and the service does not start its worker without it.

*What ffprobe and ffmpeg may do with a video (stage A1 of the security work, 2026-12-30).* Both programs look into all streams of a file before they do what they are asked for, and decode a little of each. Seen with versions of 6.1.1 and 9.1 that were built to report every decoder: a cover picture, an attached picture and a second video stream were decoded in every run, also by ffprobe. So every command for a video is made in one place, `media_commands.py`, with all restrictions:

| Restriction | Value | Against |
|---|---|---|
| Protocols and formats | local files; MP4 and WebM | a file that names another file or an address |
| Decoders | pictures: H.264, HEVC, VP8, VP9, AV1. Sound: AAC, MP3, Opus, Vorbis, FLAC, AC-3, E-AC-3, PCM with 16 or 24 bits | the several hundred others, which hardly any video needs and where most of the known defects are |
| Decoders, only for ffprobe | in addition the subtitles `mov_text` and WebVTT, and JPEG and PNG for cover pictures | ffprobe refuses a whole file if it may not open one of its streams |
| Size of a picture | 36,194,304 pixels: the limit of the table above, with 64 more on each side, because decoders fill a picture up to whole blocks and ffmpeg counts those too | a picture that becomes larger than the file has stated |
| Streams | 16 | each stream gets a decoder with pictures of its own |
| Threads of each decoder | 4 (before: one more than the computer has processors) | each keeps pictures in memory |

- **A refused video fails for good, at the first attempt**, with "This kind of video is not supported.", "The picture of the video is too large." or "The video file contains too many streams." ffprobe's exit code and answer do not tell this apart from a problem of the computer, so its error texts are read as well (`ffprobe_refusals.py`): the whole line has to be ffmpeg's own, with our own list or limit in it, and ffprobe's answer has to fit. The texts can quote the video. They are read in pieces, only one line of at most 1,000 bytes is kept at a time, and nothing of them is saved or logged. Everything else stays a temporary problem.
- **JPEG and PNG are only for covers.** A video whose own picture is not one of the five formats is refused, also if ffprobe could open it.
- **What changed for videos:** those with MPEG-4 Part 2 pictures (cameras and phones of the 2000s), with a stream in another format, with a cover in BMP, or with a second video stream that is too large and stops ffprobe (H.264 does, VP9 does not) were processed before and are refused now. All others give exactly the same times, pictures and sound as before (TESTING.md), so evidence that was collected earlier stays valid.
- **Threads that are not limited:** those of the encoder that writes our own small pictures. It does not see the file, only pictures that are already decoded and scaled down.
- **Measured** (macOS, ffmpeg 9.1): the memory of three small files made to use much of it fell from about 1,250 to 20 MB, from 1,550 to 500 MB and from 1,600 to 400 MB. Four threads are slower than all processors, and still 7 times faster than playing a 4K video in HEVC.
- **What this is not.** It makes the part of ffmpeg that a video can reach smaller. It is **no isolation, and no hard limit**: the code that reads the structure of the file is not covered, and a defect in a decoder that is left could still be used. What an attacker finds then is the subject of Section 6.7.

*Limits (memory, processor time, the files that ffprobe can reach, and what remains after a killed service are solved by Section 6.7):*
- **A disk that hangs.** A program that waits for such a disk may not react even to `SIGKILL`. The worker waits 5 s for it to end, logs a warning and goes on; the system ends the program when the disk answers. Finding the file and asking for its size happen in the service itself and have no time limit. On a local disk this does not matter; it has to be solved before the storage moves to a network.
- One video can occupy the worker for about 12 minutes at worst (30 s for the facts, 5 minutes for a scan, 5 minutes to read the file, 1 minute for the thumbnail).
- If the storage is away for longer than about a minute, each job that is tried in that time uses up its three attempts and fails.

**Segments as built (Phase 2, step 2.9).** `split_into_segments` (`app/indexing/segmentation.py`) turns the duration into a list of times. It is a logical division: the video is neither cut, decoded nor changed, and no file is made.

- 10 s long with 2 s of overlap (`SEGMENT_LENGTH_MS`, 2,000 to 60,000, and `SEGMENT_OVERLAP_MS`, 0 to half of the length). **These are starting values and not shown to be the best.** Phase 4 compares them with others on real questions (open decision 7).
- Whole milliseconds everywhere, also in the settings, so nothing is rounded. A segment includes its start and not its end.
- The first starts at 0 and the last ends at the duration, without a gap. Every segment has the full length except the last, which is shorter but always longer than the overlap. A video shorter than one segment is one segment.
- The same duration and settings always give the same list, so nothing is saved in this step and a repeated attempt calculates it again. Settings that make no sense stop the start of the service.
- One hour gives 450 segments and 12 hours 5,400; with the most demanding settings allowed, 43,199.
- *Limit:* the duration is the file's claim. If the sound is longer than the picture, the last segments have no picture; step 2.10 has to handle that.

*Required of the later steps:*

- **Step 2.12b saves with the results** (built) the segment length, the overlap and a version of the method. Without them, results made with other settings could not be recognized and replaced.
- **Overlapping time must not be processed twice** (Section 6.3).
- **Saving in the middle (checkpoints)** was decided in step 2.11: evidence after each batch, segments only at the end (Section 6.4).

*Later, only if measured to be better:* boundaries at changes of slide or scene; boundaries at sentences or topics, which need the real transcript of Phase 3. Chapters shown to the user are a feature of their own (Section 17.3).

**OCR cost note:** OCR on every kept picture can be the slowest step. It reuses the pictures from step 3 (no extra decoding), and the sampling rate for OCR is configurable separately if needed — tuned by measurement.

### 6.3 Evidence, segments and topics

> **Status: approved on 2026-12-27.** The separation is binding. The segments (step 2.9), the visual evidence (step 2.10) and the evidence in the segments (step 2.12b, Section 6.5) are built.

Three things have a time in the video, and are easily mixed up. Each has its own purpose, and none decides the size of another:

| | What it is | Made | Example |
|---|---|---|---|
| **1. Evidence** | What was seen, written or said at one moment, with its original time | once for the whole video (steps 2.10 and 2.11; real models in Phase 3) | "at 184,000 ms the slide says *LL rotation*"; the word "rotation" from 185,200 to 185,700 ms |
| **2. Retrieval segments** | Windows of time that are indexed and found by a search | from the duration alone (step 2.9) | 176,000 to 186,000 ms |
| **3. Topics and chapters** | Parts that belong together by their meaning, shown to the user | later, from the evidence (Section 17.3) | "Why rotations are needed", from 2:41 to 9:05 |

Rules:

- **Evidence belongs to the video and not to a segment.** It keeps its original time in milliseconds. A segment gets the evidence whose time overlaps it, however briefly, so evidence in an overlap serves both segments. *Made precise in step 2.12b:* the time of a picture is not only the moment it was taken but all the time it was shown (Section 6.5).
- **The segment length does not decide how often pictures are sampled.** That is a setting of its own.
- **Each frame is decoded and each second of sound is transcribed once**, however much the segments overlap.
- **Other segments or topics can be made from the same evidence**, without the video. Comparing segment lengths in Phase 4 depends on this: otherwise every comparison would run all models again.

**What research does.** Read in the papers themselves on 2026-12-27. The numbers are the choices of other systems for other tasks; none of them was measured on this system.

| Source | What it uses | What it means here |
|--------|--------------|--------------------|
| [QVHighlights](https://arxiv.org/abs/2107.09609) (Lei et al., 2021): moments that match a question | Marks and features every 2 s, in videos cut to 150 s | Fine sampling next to longer moments: two separate scales |
| [AVLectures](https://arxiv.org/abs/2210.16644) (Singh S et al., 2022): dividing lectures into topics | Clips of 10 to 15 s that do not cut subtitles. These gave better results than 4 to 8 s and 20 to 25 s. On-screen text from one frame every 10 s, because sudden changes are rare in lectures | Supports 10 s as a *starting* value, for topic boundaries and not for search. Its frames for text are five times sparser than the 2 s to be tried here |
| [VideoRAG](https://arxiv.org/abs/2502.01549) (Ren et al., 2025): answers from very long videos | Clips of 30 s with 5 frames each at first | Longer segments are a real alternative |
| [SceneRAG](https://arxiv.org/abs/2506.07600) (Zeng et al., 2025): scenes instead of fixed lengths | A language model finds scenes in the transcript, in chunks of 5 minutes with 10 s of overlap; typically a frame every 6 s, at most 10 for each scene. Argues that fixed lengths break the context | An argument for topics later. It needs a transcript first |

Another paper is called [VideoRAG](https://arxiv.org/abs/2501.05874) too (Jeong et al., 2025, about finding whole videos); it is not the one meant here.

#### The clock

All times in the system are those of the **file's own clock**: duration, segments, evidence, later the transcript, and seeking in the player. It normally starts at 0, but some recordings start later.

*Checked on 2026-12-27* by asking Chrome which picture it shows at which time, for ten made-up files whose pictures tell their own number: MP4 and WebM, starting at 0 and at 7.3 s, with the picture or the sound one second later, with a negative start, fragmented, and without a stated duration. In every one, Chrome's time was the time that ffmpeg reads with `-copyts`. A file that starts at 7.3 s shows its first picture at 7.3 and not at 0. Safari and Firefox were not checked: that is required before the player uses these times (step 2.19).

- `duration_ms` is the **end** on that clock, which is the length of the player's timeline. *Changed in step 2.10:* step 2.7 counted from the first packet to the last, so a WebM without a stated duration that starts at 7.3 s and has 6 s of content had 6 s and not 13.3. The limit of 12 hours counts on the same clock.
- For a file that starts later than 0.1 s, the stated duration is not used: ffprobe gives sometimes the end and sometimes the time from start to end. The packets are scanned instead.
- Uneven picture times are kept as they are. Reading a video in parts gives the same times as reading it at once.

#### Visual evidence as built (step 2.10)

ffmpeg reads the video once, in parts of ten minutes. Every part ends with a whole second, except the last one, which ends with the video (*changed on 2026-12-29*). So no second is divided between two parts.

1. **Look** at the first picture of every half second (`EVIDENCE_LOOK_MS`), with its own time.
2. **Different or not:** `mpdecimate` compares it with the last different one, in squares of 8 x 8 points. It differs if one square differs by 14 or more for each point, on average. An unchanged picture is repeated every 30 s.
3. **Choose** (`frame_selection.py`): the first and the last of the part; each that stays for a second (`EVIDENCE_STILL_MS`); one every two seconds while things move (`EVIDENCE_MOVING_MS`); and one right after a cut.
4. **Keep** as JPEG, at most 1280 points on each side (`EVIDENCE_MAX_SIDE`).

Pictures are not refused for being dark or blurred, unlike thumbnails: they can still show something.

*Storage.* The picture is a file, `<EVIDENCE_DIR>/<job id>/<time in ms>.jpg` (default `data/evidence`, written only by the ai-service). `retrieval.visual_evidence` (migration `0005`) has job and time, which identify the picture, `observed_until_ms`, width, height and size. A segment finds its evidence by time; there is no table of links.

`observed_until_ms` is the time of the next look that differed. It is **inferred** from looks half a second apart, and is no proof that nothing changed in between.

*Order of saving, and crashes.* Files get their final name by a rename, then one transaction saves the rows together with `index_jobs.evidence_until_ms`, the time up to which the evidence is complete.

| The service ends | What is left | At the next attempt |
|---|---|---|
| before or while files get their names | files without a row | removed; the part is done again |
| before the commit | the same | the same |
| after the commit, also if the answer was lost | rows and their files | goes on with the next part |

Only the database decides which files belong to a job, and it is read anew before anything is removed. `index_jobs.evidence_settings` keeps the settings and `ALGORITHM_VERSION`. If they differ from the present ones, or a file is missing, cannot be read, or is not the picture that was saved (its SHA-256 is compared), all evidence of the job is removed, rows first, and made anew: one job never mixes two settings. *Guaranteed* for a crash of the service. *Not guaranteed* for a loss of power: files are handed to the disk with `fsync`, but on macOS and some disks that does not mean that they are written.

*Never incomplete without saying so.* The step returns only when the evidence is complete to the end. ffmpeg cannot be asked whether it decoded everything: for the same damaged MP4, version 9.1 fails and 6.1.1 reports a success with three quarters of the pictures missing, and for a damaged WebM both report a success. So ffprobe first lists in which seconds the file has pictures, and every part is compared with the seconds in which ffmpeg saw one.

*The borders of the parts (corrected on 2026-12-29).* Before, a part was always exactly ten minutes long. If a video began at 1.5 s, two parts met in the middle of a second, and if its only picture came after the border, the first part counted the second as missing although the next one saw it. This could turn five missing seconds, which are accepted, into six, and the job failed for good. Three details belong to it:

- The first second of a video is expected too, also if the video begins in the middle of it. Before, damage there was not counted.
- ffmpeg does not begin exactly at a border, so a picture there could be missing from both parts. It cuts at the exact time, while everything here counts whole milliseconds. And it can only begin at a key frame, which it chooses by the order in which the pictures are stored. In a video with long gaps between its pictures, like the recording of a still screen, it could choose a key frame after the border, and the pictures before it were never decoded. ffmpeg now begins to read earlier, and the time in milliseconds decides to which part a picture belongs. How much earlier is counted in pictures and not in time: 17 seconds that have a picture, because H.264 and H.265 store a picture at most 16 places away from where it is shown. A fixed 30 s, the first attempt, still lost a picture with gaps of 31 and 60 s.
- The times that ffprobe lists are rounded to milliseconds too, like those of the pictures. Otherwise a picture at 1.9996 s would be expected in second 1 and seen in second 2.

*The last picture.* Recordings made by a browser (`MediaRecorder`) can state as their end the moment in which their last picture appears. This picture then did not belong to the video: it was lost, and its second counted as missing. In two of four real recordings of Chrome this happened. If the last picture appears at the stated end or later, the video now ends 1 ms after it, also in `index_jobs.duration_ms`. What was trimmed off an MP4 without encoding it again is still in the file, marked as discarded by ffprobe, and does not count.

*Limits:*

- If a file states an end much earlier than its last picture, the pictures up to there are collected, but speech is only looked for up to the stated end. No real file of this kind was found.
- In a trimmed MP4 with long still periods, players disagree. If the picture that was on the screen at the cut began before it, Apple's player goes on showing it, while ffmpeg and Chrome begin with the next picture, at 0. The evidence follows ffmpeg and Chrome, which the times of the product are those of. Found with a made-up file; no missing second is noted.
- One picture with a wrong, much too late time makes the video as long as this time. The limit of 12 hours holds: beyond it, the job fails. Below it, the limit for stored pictures grows with the length, as for any video of this length, and the empty time costs little: a picture 12 hours late took 3 s.

The times of the pictures are still those of the file. `ALGORITHM_VERSION` was raised to 2, so an unfinished job of the earlier version collects its pictures anew and does not mix the two.

What counts as missing:

| | Counted as missing |
|---|---|
| A picture was seen, and not kept because it showed nothing new | no |
| The file has no picture in this second, as in some screen recordings | no |
| The file has pictures in this second, and none of them could be decoded | **yes** |
| Some pictures of the second were decoded and others not, or one was decoded with visible errors | no: this is not noticed |

A job fails, and its evidence is removed, if

- **more than five seconds in a row** are missing, also across the border of two parts and after a restart;
- more than 5% of the seconds of one part are missing, and one more;
- the file ends more than five seconds before the end it states, or, in a short video, more than 5% and one second: it was cut off. *Since step 2.12c* fewer seconds are noted as missing; before, they were forgotten. A tenth of a second is ignored, because complete files can state it too much. Not seen: missing seconds right before a cut-off end are not added to it, so up to about ten in a row can be accepted. And subtitles that end later than picture and sound make a complete WebM look as if it were cut off;
- a time limit (`EVIDENCE_PART_TIMEOUT_SECONDS`) or a storage limit is passed.

ffmpeg takes a disk that fails for the end of the video, so the whole file is read once at the end; if that fails, the evidence is removed and the job is tried again.

**Missing evidence proves nothing.** A job that succeeds can miss a few seconds. They are saved in `index_jobs.evidence_missing_seconds`. And between two looks, half a second apart, or between two kept pictures while things move, something can have happened that no picture shows. So a later step, a model or an answer may say "it was not found in the evidence", and never "it did not happen". Steps 2.11 and 2.12 and the answers of Phase 5 have to respect this, and use the missing seconds.

| Limit | Measured | Enforced | When passed |
|---|---|---|---|
| One picture | up to 228 KB | 2 MB | the job fails |
| Files of one part before the choice | 90 MB (`test1`) | 500 MB | the job fails |
| Kept pictures | 168 MB for an hour (`test1`); about 100 KB each in seven other videos | 500 MB for each hour, at least 500 MB | the job fails |
| Free disk space | | 5 GB must stay free (`EVIDENCE_MIN_FREE_DISK_BYTES`) | tried again later |
| Memory of ffmpeg | up to 265 MB for ten minutes of 1080p or 4K; 1.75 GB for 8192 x 4320 in AV1 | 3 GB for its container, `DECODER_MEMORY_BYTES` (Section 6.7) | |

The first, second and fourth are checked about five times a second while ffmpeg writes. Between two checks it can write more: about 10 MB, estimated from the fastest speed that was measured. The space of other programs is not reserved.

*Cost, measured on the developer's Mac:* 0.5 to 5.7 s for two minutes of video. *Estimated* from that: 3 to 35 minutes for 12 hours, and up to 2.4 GB.

#### Why this way: the experiments of 2026-12-27

*Finding small changes.* Ten made-up changes (a new line, an exponent from 2 to 3, one stroke on a board, pale text), each compressed normally and strongly:

| Method | Found | |
|---|---|---|
| Squares of 8 x 8 (`mpdecimate`) | 10, 10 | also reports a moved mouse and a shaken camera |
| SSIM at its worst place | 10, 10 | needs code or a library |
| pHash | 6, 5 | make the whole picture tiny, |
| dHash | 4, 8 | so details vanish |
| Histogram | 6, 3 | sees colours and not places |
| Average difference | 0, 4 | one line vanishes in the average |

*Against one picture every 2 s.* Ten videos; an object is shown for one second at random times:

| Video | Kept in an hour | Object seen |
|---|---|---|
| Still picture, clean slides, writing on a board (made up) | 1800 → 120, 300, 1200 | 47% → 100% |
| Screen recording | 1800 → 2040 | 52% → 62% |
| Lecture with the speaker's camera, film, sport, interview, documentary | nearly the same | nearly the same |

So the gain is shown only for quiet videos; for the others it is neither better nor worse. Keeping a picture right after a cut raised the number by 13% in a film (400 s, 88 shots) and found both shots shorter than a second, which were missed before.

*How often to look.* In a real lecture, 100% of the words that were on the screen for two seconds or more were in the pictures taken every 2 s, 91% every 5 s and 74% every 10 s.

*Size.* Letters 12 points high on a 1920 x 1080 screen: 97% of the words could still be read at 1280, 52% at 960. At 10 points: 38% at 1280, 87% at 1600.

*Tried and refused:* ignoring areas that move all the time, such as a speaker in a corner. It saved 17% in one lecture and nothing in films, for much more code.

**Limits of these experiments:** one or two videos of each kind; no real lecture with a board; the still picture, the slides and the board were drawn. The thresholds are starting values. The text reader of macOS was used only to measure.

**Known limits of the method:** an event shorter than two seconds in a moving video is missed about every second time. A speaker who moves in a corner makes every picture look new. Very pale changes stay below the threshold. Evidence of failed or deleted videos is removed in step 2.18.

**Evaluation plan for Phase 4** (on the evaluation set of Section 9, with the metrics of Section 9.2):

1. Segment length and overlap: 5/1, 10/2, 20/4 and 30/5 seconds, from the *same* evidence.
2. Frame interval: 2, 5 and 10 s, with and without skipping duplicates.
3. For each: Recall@K, MRR and nDCG@K, Recall@1 at IoU 0.5 and 0.7, the time to index a minute of video, and the number of frames and rows.
4. Separately for lectures with slides, writing on a board, and other videos, because they change at different speeds.
5. One thing is changed at a time. The starting values stay unless another is measurably better.

### 6.4 Analysis: what the models have to deliver (step 2.11)

> **Status: built in Phase 2, step 2.11 (the way through the pipeline) and step 2.12a (keeping the results in PostgreSQL).** No model is chosen or installed, so the running service analyses nothing and notes that. Everything is tested with simulated models that exist only in `tests/`.

| Part | Knows | Does not know |
|---|---|---|
| **Model** (`app/ml/contracts.py`: `SpeechRecognizer`, `TextDetector`, `ImageEncoder`) | files in, evidence out | jobs, database, segments |
| **Stage** (`analysis_stages.py`), one for each kind | how a video is divided into batches, the clock of the video | how results are kept |
| **`AnalysisStep`** | the order, going on after an interruption, stopping | which model runs |
| **`AnalysisResults`** (an interface; `DatabaseAnalysisResults` implements it) | how evidence and progress are saved | models |
| **`AudioExtractor`** | ffmpeg and the clock | speech |

The order is speech, on-screen text, visual vectors, one after the other in the worker's thread. A model is given to its stage once and not for every batch. *Changes to earlier sections:* Section 4.3 planned loading all models at the start and a thread pool. Instead a model is to be loaded when it is first needed, and nothing runs in parallel until a measurement asks for it. Both are Phase 3.

**Batches.** Five minutes of sound, or 16 pictures; starting values, set where the stages are made. They become settings of the service together with the first model. A batch is identified by its run (below) and its number, never by its time alone. Pictures are handed over as paths of the visual evidence, so the video is not decoded again, and nothing here knows the search segments.

**Saving in the middle: decided.** Evidence is saved after each batch, together with the note that the batch is done. The segments, which are what a search sees, are written only at the end and all at once. So a long video does not start from the beginning, and an index that is not complete is never visible.

**Runs.** A run (`analysis_runs`) is one model on one video. It belongs to the video and not to a job, so a second job finds it and goes on with it, or has nothing left to do. Its identity is all of the following together, and the database allows each combination only once:

| | |
|---|---|
| Video, kind of analysis, sound track | the track is always 0 today |
| Source of speech | SHA-256 of the video, the stream, start and end |
| Source of text and vectors | SHA-256 of the times and the contents of all pictures, in their order |
| Model | name, version, settings, and whether it is simulated |
| Method | how the video is divided into batches, and the version of the method (`AUDIO_METHOD_VERSION`, `PICTURE_METHOD_VERSION`) |
| Size of the vectors | a run cannot contain vectors of two sizes; the database refuses them |

If one part changes, it is another run, and the earlier one stays as it is. So replacing a model repeats only its own analysis, results are never mixed, and models can be compared later. `job_analyses` says which run a job has used, and how it ended; a run that a job refers to cannot be deleted. Which results are the active ones of the product is decided by the active index (Section 6.5). *Since step 2.12b* the SHA-256 of the whole video is part of the identity of every run, also of text and vectors, so that an index has only results of one and the same file. Nothing removes old runs yet (step 2.18). A newer ffmpeg does not repeat the speech; for that, `AUDIO_METHOD_VERSION` is raised.

**Saving a batch** is one transaction (`DatabaseAnalysisResults.save_batch`):

1. The job is locked, and must still be running.
2. `batches_done` moves from n to n + 1, only if it is n. If the batch is counted already, nothing happens. So a save whose outcome is unknown can be repeated, and if a model answers differently the second time, the first answer stays.
3. The results are added.
4. `attempts_without_progress` of the job becomes 0 (Section 5.5).

No transaction is open while a model or ffmpeg works. **A result is saved once, but it can be calculated more than once:** if the process ends before the commit, the next attempt gives this batch to the model again. This is at-least-once execution with idempotent saving, and not exactly-once execution.

*Measured on the developer's Mac:* the 1,350 batches of twelve hours, with 21,600 made-up vectors of 768 numbers, are saved in 8.4 s, the slowest batch in 25 ms.

**If the file of a video changes.** The backend never replaces a file. It is checked all the same:

| When | How it is noticed | What happens |
|---|---|---|
| Between two attempts, also in the middle of the pictures | size, modification time and status change time of the file, saved with `evidence_settings` | the evidence starts anew |
| Between two attempts, if these do not show it | SHA-256 of the whole file, once it is known | the evidence starts anew |
| While it is read, or by a model | the state of the file before and after | nothing is saved from it; the job is tried again |
| If it looks damaged because it is just being replaced | the same | the job is tried again and does not fail for good |

The SHA-256 is calculated while the file is read to its end anyway (Section 6.3), 0.1 s more for 571 MB. *Not noticed:* on a file system that does not keep reliable times, a change of the content with the same size, if it happens before the SHA-256 is saved for the first time, or after it was calculated in the same attempt. Copying or renaming the file, or changing its permissions, repeats the pictures without need, but not the analysis.

**If a kept picture changes.** Only this service writes the pictures, so the likely reasons are a damaged disk or a change by hand. A wrong result would stay: the next job finds the run and uses it again. So the SHA-256 of the files is compared with the one saved when they were collected:

| When | What happens |
|---|---|
| At the beginning of every further attempt, all pictures (`EvidenceStep`) | if one has changed or cannot be read, all are collected again. The same pictures give the same run, so batches that are saved are not repeated |
| After every batch, its pictures, before the results are saved (`PictureBatches`) | nothing is saved from the batch, and the job is tried again. Also if the model failed: a damaged picture can be the reason |

So a change is noticed whether it happens before the analysis, while a model works, or between two attempts. *Cost, measured on the developer's Mac:* about 0.1 s for 1,800 pictures of 100 KB (180 MB), and 1 ms for a batch.

*Not noticed:*

- **A change that is undone before the next comparison.** If a picture is different only while the model reads it, the result is wrong and is saved. Shown by an experiment. Closing this gap would mean giving the model a copy that was checked, which was not judged worth it.
- A change after the last batch of a picture is saved. The results are right then; the next attempt of the same job notices it.
- A change of the SHA-256 in the database itself.

*Results from before 2026-12-28* were made without this comparison. `PICTURE_METHOD_VERSION` was raised from 1 to 2, so they belong to other runs and are not used again. They are not deleted. The speech does not depend on pictures and is not repeated.

**How an analysis can end:**

| | Shown by |
|---|---|
| Finished, with results | `COMPLETED`, and evidence |
| Finished, and nothing was there (nobody speaks) | `COMPLETED`, no evidence |
| The video has no sound or no pictures | `NOTHING_TO_ANALYSE` |
| No model is configured | `NOT_AVAILABLE` |
| A problem that can pass | `TemporaryProcessingError`: the job is tried again and goes on after the last batch that was saved |
| A problem of the video, or an invalid answer of a model | `ProcessingError`: the job fails, and finished analyses stay |
| Shutdown | `ProcessingStoppedError`: the attempt does not count |

A job without models ends as `SUCCEEDED`, as before. This means that the job is finished and not that the video was analysed; the interface may not claim that (Section 5.7). Whether a job can succeed with one failed analysis, marked as incomplete, has to be decided before Phase 3.

**Checks.** Every answer is checked before it is saved (`app/ml/answer_checks.py`): times inside the clip, in order and in whole milliseconds; exactly one answer for each picture; the stated number of dimensions; no "not a number" or infinity, and a length that the database can compare (Section 6.6); confidence from 0 to 1; text that PostgreSQL can store; and limits of size. The error never quotes the answer.

**Sound.** ffmpeg writes a batch as a temporary WAV file (16 kHz, one channel), which is removed after the batch. It is not kept, because making it is cheap: `test1`, 12 minutes, took 1.2 s in three batches and 21 MB of memory on the developer's Mac, while the sound of 12 hours would need about 1.4 GB.

- *It must not move.* Sound can begin later than the picture or have a gap. A plain extraction leaves these out: in an experiment, sound that begins one second late came one second too early. They are filled with silence. In the tests, tones at known times are found within 40 ms, for MP4 and WebM.
- *Damaged sound looks like silence.* So ffmpeg also lists the packets in the file and the pieces that it decoded. A second with packets and nothing decoded is saved as missing. The limits are those of the pictures (Section 6.3): 5%, and five in a row, also across batches.
- *Sound whose kind changes in the middle*, for example from mono to stereo, makes ffmpeg fill in the silence twice, and everything after it moves. This is noticed by the length of the file, and refused.
- *Several sound tracks and languages* are not supported yet, and need no new design: the facts of a video already list every track with its stated language, the extractor takes the track from one place (tried with a video that has two), the language a model is set to belongs to its `settings`, and a run has a number for the track. What is missing is the choice of the track.
- *Limits:* only the first sound track is used. If ffmpeg is killed together with the service in the last attempt of a job, its temporary directory stays; the clean-up belongs to step 2.18.

**Why text vectors are not here.** A vector of text describes the words of one search segment. So it depends on the length of the segments, while everything here depends only on the video. If they were made here, another segment length would mean running this step again. They are made afterwards from the saved words and lines (Section 6.6, step 2.12c).

**Required of the later steps:**

- *Step 2.17:* the backend can call a video failed whose earlier index still works.
- *Phase 3:* a word on the border of two batches can be cut in two. `AudioClip` has its own times, apart from those of its batch, so that a clip can begin earlier and the words in the overlap can be assigned by their time. An adapter has to bring a model's answer into the agreed form (blank text, times slightly after the end) and to raise `TemporaryProcessingError` when the memory is full. A model cannot be interrupted within a batch, so a batch must be short.
- *Phase 3, vectors* (**solved in step 2.12c**, Section 6.6)*:* pgvector keeps numbers with about 7 digits (`float32`), and the check of an answer looks at Python's more exact ones. Tried on 2026-12-28: a vector of eight times 1e-46 passes the check and is stored as zeros, and with 1e-25 or 1e20 the cosine distance is "not a number", so such a picture could never be compared. Usual vectors, with a length near 1, are not affected. Before the first real model, the check has to look at the converted numbers and at the length of the vector.

### 6.5 Search index: segments with their evidence, and which index is active (step 2.12b)

> **Status: built in Phase 2, step 2.12b.** Nothing searches yet (Phase 3). The running service has no model, so it analyses nothing and builds no index.

A **search index** is one set of segments of one video, with the settings and the analyses it was made from. It never changes. Other results or settings give another index beside it. The **active index** of a video is the one that a search has to use.

| Part (`app/`) | Knows | Does not know |
|---|---|---|
| `indexing/segment_content.py` | which evidence belongs to which segment | the database, jobs |
| `indexing/search_index.py` | when two indexes are the same, and which one may replace the active one | SQL |
| `indexing/index_step.py` | the order: build, publish | SQL, the rules |
| `repositories/search_index_repository.py` | SQL and locks | the rules |
| `jobs/worker.py` | the status of the job, which only it decides | what an index is: it calls `finish` of its processor |

**Which evidence a segment gets**

- **Spoken parts** that overlap the segment, whole, in the order of time.
- **Pictures** whose time from `time_ms` to `observed_until_ms` overlaps it. A slide that stays for a minute is kept only once, at its beginning; by that moment alone, the later segments would have no picture. In an experiment with a still slide, that were 11 of 15 segments.
- **Not** where every second of the overlap is missing: then nobody knows what was shown. The second in which the picture was taken always counts as seen.
- **No minimum length.** Every kept picture is at least in the segment of its own time, so a short event that was seen is not lost here. A test holds this rule.
- **On-screen text** of these pictures. The same line is taken once for each segment, with the time of the first picture that shows it. This time can be before the segment.
- **The vector** is the mean of the vectors of these pictures, calculated by PostgreSQL. It is empty if there is none, or if the vectors cancel each other: zeros have no direction and could not be compared.

**Building** is one transaction: the index, the runs it uses and all segments. There is no state "being built", because nobody can see a part. Only the analyses of the job itself are used, and each must have ended. If no analysis has a result, there is no index. If the video has an index with the same identity already, that one is used. The identity contains the version of the method, the segment settings, the SHA-256 and the duration of the video, the times of the pictures, the missing seconds, and the outcome and run of every analysis.

**Publishing** happens later, in the transaction in which the job succeeds. So a job never succeeds without the decision about its index, and an index is never active for a job that did not succeed. `job_indexes` keeps the outcome:

| Outcome | Active index afterwards |
|---|---|
| `PUBLISHED` | the one of this job |
| `NEWER_JOB_PUBLISHED`: a job that was accepted later has published already | unchanged |
| `WOULD_LOSE_ANALYSIS`: the active index can do something that this one cannot (for vectors of text, see Section 6.6) | unchanged |
| `SIMULATED`: made from simulated results. Only in tests | unchanged |
| `NOTHING_ANALYSED`: there is no index | unchanged |

- **The job is `SUCCEEDED` in every case.** So its status does not say whether a video can be searched.
- **Which job is newer** is decided by `accepted_order`, a number that the database gives, and not by the clock, which can go back.
- **Only a job that has published stops older ones.** A newer one that was refused does not.
- **"Active" means the last one that was completed, not the best one.** Quality is not measured here.
- **The earlier index stays.** Going back to it is possible in the data, but there is no function for it.

**Two jobs at the same time.** Today one worker runs, but the rule does not depend on it. The first index of a video is inserted, and a second job waits for that insert. Otherwise the row of the active index is locked, and only then, *in statements of their own*, the other values are read. An experiment showed why: a statement that waits for a lock still sees the other tables as they were before it waited, and the older job won.

**What PostgreSQL itself refuses:** an index with a run of another video, another content of the file, another kind, a missing batch, or with simulated and real runs together; a simulated index as the active one; two active indexes of one video; the same index twice; and deleting a run, a job or an index that is in use.

*Measured on the developer's Mac with made-up data:* 12 hours with 21,600 pictures, 324,000 lines of text, 108,000 spoken parts and vectors of 768 numbers are built in 2.6 s (5,400 segments), and in 6.2 s with the most demanding settings (43,199 segments). Publishing took 14 to 26 ms.

*Limits:*

- What step 2.10 did not keep cannot be found here either: an event between two looks, or some of the fast changes in a moving video.
- A picture stands for its whole time, although it is not known that nothing changed between two looks.
- The mean vector mixes different pictures of one segment. Whether this is good enough is measured in Phases 3 and 4; the vector of each picture stays saved.
- If the file of a video were replaced by one with fewer kinds of evidence, for example without sound, the index of the old content would stay active (`WOULD_LOSE_ANALYSIS`). The backend never replaces a file.
- Old indexes and runs are not removed yet (step 2.18).
- That an index has all its segments follows from the single transaction. The database has no rule that would notice a missing one.

**Required of the later steps:**

- *Step 2.17:* the API has to say whether a video has an active index, and the interface may not say "Ready" only because a job has succeeded.
- *Step 2.18:* the clean-up may only remove an index that is not active, and has to delete in the order that the foreign keys demand.
- *Phase 3:* a search reads the active index only. It has to check that the vectors of an index come from the model of the question: vectors of another model with the same size give no error, only wrong results. An analysis that is missing is reported as "not analysed" and never as "not found".

### 6.6 Vectors of the text (step 2.12c)

> **Status: built in Phase 2, step 2.12c.** No text model is chosen or installed, so the running service notes "not available". Everything is tested with a simulated model that exists only in `tests/`. Nothing is known yet about the quality of a search.

What was said and what was written on the screen get vectors of their own. They are different evidence, and a search can use and measure each alone. The original texts stay as they are in the segments.

| Part (`app/`) | Does |
|---|---|
| `ml/contracts.py`, `TextEncoder` | the contract: does a text fit, and one vector for each text. What a model wants in front of a document is added by its adapter and named in its settings. Questions come with the search, in Phase 3 |
| `indexing/segment_source.py` | reads the segments of a video. The vectors and the index are made from the same ones |
| `indexing/text_preparation.py` | the copy that the model sees, and the division of long texts |
| `indexing/text_vector_stage.py` | batches, and one vector for each different text |
| `indexing/text_vector_step.py` | collects the texts, and runs the stages with `AnalysisStep` |

**Two runs of `AnalysisStep`.** The first one finds the evidence, the second one makes vectors of its words. Each is given the kinds that it is responsible for and leaves the others alone. Before, it noted every kind without a stage as not available: a second run would have removed the results of the first from the job, and the index with them.

**What the model sees.** Only the spelling of equal letters is made the same (Unicode NFC). Spaces, lines, capital letters and signs of formulas stay. *The models do not keep all of this:* the tokenizers of `multilingual-e5-large` and `bge-m3` turn `²` into `2`, and tabs and line breaks into spaces (read in their files on 2026-12-29). So the exact form of code and formulas is found by its words.

**One vector for each different text.** A slide that stays is the text of many segments, and is encoded once. In a recorded browser presentation 80 segments had 17 different sets of pictures. Reuse ends at the video and at the kind.

| Identity of a run | Identity of a text |
|---|---|
| video and its SHA-256, kind, model with version and settings, method, size, and the SHA-256 of **all texts in their order** | SHA-256 of the prepared text |
| "May this work go on?" Another order is another run, so a batch can never be mixed up | "Whose vector is this?" |

| If this changes | This is done again |
|---|---|
| the model for text on the screen | this text and its vectors |
| the speech model | the speech and its vectors, but only if it hears other words |
| the text model | the vectors of text |
| length or overlap of the segments | the vectors of text. No picture, sound or text is analysed again |

**Long texts.** Nothing is cut off silently. A text that the model does not accept is divided in its middle half, at a line, else at a space, else between two letters, until every piece fits. So a title alone is no piece, which would weigh as much as a paragraph. Its vector is the plain mean of the pieces. This is a first baseline and not shown to be good; a weighted mean, or several vectors for one text, are alternatives to be measured. `text_vectors.problem` says why a text has no vector: `TOO_LONG`, more than 64 pieces, or `NO_DIRECTION`, the pieces cancel each other. The job goes on, the log names the number of such texts, and they are still found by their words.

**Limits.** A batch has at most 32 texts and 32,000 characters; a longer text is a batch of its own, and the model gets its pieces in groups with the same limits. Starting values, to be measured with a real model.

**Which vectors can be compared.** pgvector adds up squares in 32 bits. *Measured:* from a length of 1e-18 to 1e18 a distance is right to 5e-7; at 1e-22 it is 0, so such a vector seems to match everything perfectly, and at 1e20 it is always 1. Neither gives an error. So the length has to be from 1e-6 to 1e6, for pictures too, checked in Python as the database would keep the numbers, and again by the database. An invalid answer of a model fails the job. The mean of opposite pictures in a segment is empty, as before, now also if only a rest of rounding is left. *For `halfvec` these limits would have to be found again.*

**Replacing the active index.** Each kind of analysis in an index has a state:

| State of the vectors of a text | When |
|---|---|
| usable | at least one segment has a vector |
| proven empty | the source was analysed, it has no words, and no second of the video is known to be missing: not of the sound, not of the pictures, and not at the end of the file |
| empty | the same, but some seconds are missing |
| missing | no model, no sound or no pictures, or not a single usable vector |

Usable vectors can only be replaced by usable or *proven* empty ones. Empty ones are not replaced by missing ones. For everything else the tolerance of a few missing seconds stays (Section 6.3). *Limits:* if only some of the texts have no usable vector, the kind counts as usable. And "known" is not "every": what Section 6.3 does not notice, like an event between two looks, is not known here either.

**Failures.** A full memory (`MemoryError`) is a temporary problem since this step, in a model and in every other step of a video; before, it ended the job at the first time. The limits of Section 5.5 hold, so a memory that is always full ends it after three attempts without progress, and in every case after thirty. An adapter has to raise `TemporaryProcessingError` for other problems of the computer.

*Measured on the developer's Mac with made-up data and a simulated model of 1,024 numbers:* 12 hours of speech and slides take 2.9 s for the vectors and the index together (5,400 segments, 1,690 different texts), and 9.1 s with the most demanding settings (43,199 segments). The time of a real model comes on top and is not known.

**Privacy.** A vector is not anonymous: [Morris et al. (2023)](https://arxiv.org/abs/2310.06816) got 92% of texts of 32 tokens back from their vectors, word for word. A fingerprint of a short text can be guessed. Both are protected and removed like the text itself. The logs of the service contain neither.

*The server log of PostgreSQL* could contain text of a video: when PostgreSQL refuses a row, the details of its error quote the whole row, and it writes them into its log. Tried with the five tables that have words of a video or errors of a job, it happened for each, and in the backend for the title of a video. Since the correction after step 2.12c the bootstrap of the database sets `log_error_verbosity = terse` for the whole database. This is an additional protection and no guarantee:

| Where text could appear | Now |
|---|---|
| Details and context of an error, also for text that is no valid JSON | not logged |
| Bound parameters of a query | not logged. By the documentation, `log_statement` and `log_min_duration_statement` log them; tried in every combination, `terse` leaves them out, because PostgreSQL writes them as details |
| The first line of an error | **still logged.** It can quote a value, for example a text that is used as a number. No such place is known in the code, but nothing prevents one |
| Values that are written into the SQL text itself | **still logged** if the statement fails, or if somebody turns on the logging of statements. The services only use bound parameters (AGENTS.md) |
| The passwords in the bootstrap | not logged, neither if it fails nor if the administrator has turned on the logging of statements: the bootstrap turns both off for its own session. An extension that logs statements by itself, like pgaudit, would not be covered; none is installed |
| The error that the service itself receives | still has everything. The worker logs only the type and the place of an error, and Python prints nothing if the log cannot be written (`logging.raiseExceptions`) |
| An unexpected error in the job API | **still logged with its text,** by the framework. This API handles only ids, storage keys and the state of a job, and errors of the database have a handler of their own that logs no text |

*What is left to find a fault with:* PostgreSQL's log still has the time, the process, the name of the rule that was broken, the table and the statement with its placeholders. The service's log has the job, the attempt, the type of the error, the place in the code, and for a temporary problem the type of its cause. The price: details that would help, for example those of a deadlock, are missing.

A setting of a single role would override that of the database ([ALTER ROLE](https://www.postgresql.org/docs/17/sql-alterrole.html)). Only a superuser can make one, and the bootstrap makes none. A connection keeps the setting it was opened with, so both services have to be restarted after the bootstrap. A database that is restored from a backup into a new server needs the bootstrap too. What an old log contains stays there. **The development database does not have the setting yet:** running the bootstrap on it needs its own approval, and has to be done before a real model or private videos are used.

**Required of the later steps:**

- *Phase 3:* a question has to be encoded by the same model, version and settings as the vectors of the index that is searched. A model that hangs cannot be stopped from inside the process. Exact search is the baseline: it took 9 ms for one index of 5,400 segments and 112 ms for 43,199, measured only in the database, with one user.
- *Phase 3:* the word search of PostgreSQL accepts at most 1 MB for one text. A segment with an extreme number of different words would make building the index fail.
- *Step 2.18:* deleting a video has to delete its runs, and the vectors go with them.
- *Before real models:* the database allows results in a run of another kind, for example vectors of pictures in a run of vectors of text. All four tables of results are affected. No code does it, but only a rule of the database can exclude it.
- *Before real models:* how many texts have a usable vector has to be measured, and an index may not lose a considerable part of them. Today an index in which one text of a hundred has a vector may replace one in which all have.
- *When the search is evaluated:* a damaged place next to a cut-off end can add up to about 10 missing seconds in a row, although 5 is the limit for each. They are noted as missing. Such videos have to be looked at separately.
- *Phase 3:* "no direction" is an absolute limit and fits models whose vectors have a length near 1. For a model with much longer vectors it would have to be compared with their length.

### 6.7 Where videos are decoded (stage B)

> **Status: built (2026-12-31), for the local development only.** `app/decoding` in the ai-service, `infra/decoder`. The deployment needs an arrangement of its own, see the end of this section.

ffprobe and ffmpeg are large programs in C that read files from strangers. Section 6.2 makes the part smaller that a video can reach. This section is about the rest: whoever finds a defect there gets a container with nothing in it, and not the rights of the service.

**Every run gets a new container,** and it is gone afterwards. The service starts Docker's own program with a fixed list of arguments. There is no way to decode a video outside of a container: without Docker or the image, the service does not start its worker.

```
ai-service ── Decoder ── ContainerSandbox ── docker create / start --attach ──► run-decoder ── ffprobe | ffmpeg
    ▲                                                                               │
    └──────────── ReceivedFiles, LimitedOutput ◄── stdout (text, or a tar archive) ─┘
```

| What the container does not have | How |
|---|---|
| rights | user 65534, no capabilities, `no-new-privileges`, no program with the setuid bit, Docker's list of forbidden system calls (seccomp), and a second list for the calls that change another program or its priority (`enosys`, from Debian's `util-linux-extra`) |
| a network, other programs | `--network none`, processes and IPC of its own |
| anything to read | only the one video, for reading, under the name `/in/video`. No other video, no secret, no code of the service, no Docker socket. Docker's own settings for a proxy, which can hold a password and which Docker hands on by itself, are emptied |
| anything to change | the image is read-only. Files go to `/out`, which is in the memory of the container |
| more than its share | memory 3 GB without swap, 4 processors, 128 processes, 256 open files, `/out` with a size for each command |
| more than its time | `timeout` is the first process: the container ends 30 s after the time that the service allows, also if the service is gone. No other program may touch this one: it cannot be read, and the second list of system calls forbids debuggers and changes of priority. Before that, a decoder that was taken over could stop the clock, or let it wait behind a hundred busy programs (both seen in Docker Desktop) |

- **The restrictions are checked and not only asked for.** At every start of the service, `check-isolation` runs in a container with the same options and reports what it really may do. If one value differs from what was asked for, the service does not start. *Found with it:* that nobody can write to `/` said nothing about a read-only image; the check now reads how it is mounted.
- **Nothing of it comes from outside.** The options, the image and the program are written in `container_sandbox.py`. The path of the video is the storage directory and a checked key; a comma or a quote in it, which Docker would read as a further option, stops the start.
- **The image** is `visual-memory-decoder:1`, built from `infra/decoder` with `infra/scripts/build-decoder.sh`. It is never downloaded (`--pull never`), and the service uses the number (ID) of the image that it found at its start, so another image of the same name cannot take its place while it runs.

**The results are not trusted.** Everything comes through the output of the container; there is no shared directory, because a decoder that was taken over could place a link there. Files come as a tar archive, and `ReceivedFiles` understands only its simplest form: regular files with an expected name, a limited number and size. Links, directories, paths, long names, second files of the same name and anything after the end are refused. The service creates each file itself. The amount of the output is limited while it arrives, error texts are thrown away or searched for our own lines (Section 6.2), and Docker writes no log.

**What a failure means:**

| What happened | Exception | The job |
|---|---|---|
| ffmpeg reports an error | none, `run` returns `False` | as before: the steps decide |
| ffmpeg takes too long, and is still running | `ProgramTimeoutError` | as before |
| the files do not fit | `OutputTooLargeError` | the pictures need too much storage |
| ffmpeg was ended by a signal, for example without enough memory, or sent rubbish, or ended with a code that it does not have | `DecoderCrashedError` | tried again, at most three times; no thumbnail |
| the time is over, but the container has ended or is gone, or Docker cannot say what it does | `DecoderCrashedError` | tried again, at most three times. Nothing that had arrived is used |
| the container never began: Docker is away or hangs | `DecoderUnavailableError` | tried again after 30 s, **and the attempt does not count** (`NotAvailableNowError`), however long it takes |
| the service shuts down | `ProcessingStoppedError`, or `DecoderUnavailableError` if Docker cannot remove the container | given back, **and the attempt does not count** |

The script `run-decoder` translates the exit codes of ffmpeg into its own. For every other code, and when the time is over, Docker is asked for the state of the container (`docker ps`). A code alone proves nothing: a decoder that was taken over can choose any, and would otherwise be tried for ever.

**A time limit that passes is not always the fault of the video** (fixed on 2027-01-01). Once, the container had ended after 0.06 s, but Docker's own program did not return, and a healthy video failed for good after 30 s. It did not happen again in 7,142 further runs made for this purpose. A program of Docker that did not return was seen once more in the tests, also on macOS and never on Ubuntu. The reason is not known. Now only a container that is *still running* is a video that takes too long. If nobody can say, the attempt counts, because a video could also be what stops Docker, and would otherwise be tried for ever. *What stays:*
- The service notices a lost container only at the end of the time limit, which is up to eleven minutes for a part of a long video.
- If Docker's program hangs while ffmpeg still wants to send something, the container waits and is running, and looks exactly like a slow video. This was never seen.
- A lost container while a candidate for the thumbnail is made only leaves out this candidate, as every other problem there.
- If Docker's program hangs during the check of the isolation, the service does not start, and says after 30 s that the decoder does not run with all its restrictions. No video is touched. The log names the real reason (`Docker does not answer (start)`), and starting the service again is enough.

The thumbnail has a time limit for all its runs together. With less than 2 s left, no further run begins: the container might not start in time, which looks like a Docker that is away and would never count as an attempt.

**The content is checked too:** a JPEG may not claim to be larger than what was asked for (a few bytes could claim 65,535 x 65,535, and whoever opens it would need gigabytes), the sound must have the format that was asked for, and the lists of times have a limit of 10 MB.

**Lifetime.** A container is created and started in two steps. With `docker run`, a client that was ended in the middle left a container behind that appeared later (12 of 80 attempts). After every early end, the container is removed by its ID; that Docker says so counts, not that it was asked to. If it cannot be removed, the attempt counts, and no other container starts before it is gone, so they cannot pile up. A container that can never be removed, which needs a defect of Docker, therefore stops all processing until somebody looks. If the service itself is killed, its container ends by `timeout`, and the next start removes what is left. It looks only for containers with its own label, which is made from the lock of the worker (Section 5.5): whoever holds that lock is the only owner. Other containers are never touched.

**Which decoder it was is part of the results.** Another version can choose other pictures or give other sound. The settings of the evidence and the method of the sound contain `decoder=ffmpeg <version of the package>`. So work that was begun with another version starts anew, and results of the sound are not mixed (Sections 6.3 and 6.4). The pictures themselves are compared by their SHA-256.

**Compared with the ffmpeg of the computer** (9.1 on macOS against 7.1.6 of Debian 13), 43 real videos: durations, all 584 picture times, all cuts and all seconds are the same.
- *The end of the last packet differs in nine of them,* by up to 125 ms: 7.1.6 states no length for the last packet, or a shorter one. This end is only used if a video does not state its length, and to notice a file that was cut off, where 100 ms are ignored. None of the nine changed its length, its times or its missing seconds. A recording without a stated length can end up to one picture earlier than before.
- *One file fails in another way:* its sound is xHE-AAC, which neither version can decode. ffprobe 7.1.6 gives up without an answer, so the job is tried three times and fails with a text that does not name the reason.

**Measured** (macOS, Docker Desktop with 6 processors, whole jobs without models, the faster of two runs):

| Video | On the computer | In containers |
|---|---|---|
| 10 s, 640 x 360 | 0.6 s | 1.9 s |
| 5 min, 1920 x 1080 | 6.1 s | 9.8 s |
| 1 min, 3840 x 2160 | 6.8 s | 10.4 s |
| a real 4K video (NASA) | 2.4 s | 4.5 s |

Each run costs 0.13 s more, and a short video needs nine. Longer videos lose time because the container has four processors and not all. *The memory* for the largest accepted picture, 8192 x 4320: H.264 0.9 GB, VP9 0.6 GB, H.265 with 10 bits 1.5 GB, AV1 1.75 GB. With 1 GB, two of the four failed.

**The memory must not grow with the length of a video.** It did until 2027-01-01: ffmpeg kept every picture until the next cut, 1.8 GB for ten minutes of 1080p without one. Ten minutes of a square video reached the 3 GB, and its first attempt was killed. The cuts now come from a filter graph of their own (`FrameExtractor`), and the same videos need 135 and 170 MB. The pictures, times and cuts of 53 videos are exactly the same as before. It costs up to a fifth more processor time.

**What processing uses, measured** (2027-01-01, Apple M5 Pro, Docker Desktop with 6 processors and 5 GB; the counters of each container, whole jobs without models):

| | 10 s, 360p | 5 min, 1080p | 1 min, 4K |
|---|---|---|---|
| Reading the facts (1 run) | 0.2 s | 0.2 s | 0.2 s |
| Thumbnail (6 runs) | 1.2 s, 0.7 s of processor | 1.4 s, 1.6 s | 4.3 s, 11.6 s |
| Visual evidence (2 runs) | 0.4 s, 0.3 s | 7.9 s, 28.9 s | 6.4 s, 23.3 s |
| Processor time of all containers | 1.0 s | 30.6 s | 35.0 s |
| Processor time of the service itself and of Docker's client | 0.7 s | 2.1 s | 2.4 s |
| Largest memory of a container, with the cache of the file | 59 MB | 403 MB | 458 MB |
| Starting nine containers | 1.2 s | 1.2 s | 1.2 s |
| Kept: video, pictures | 1.0, 0.1 MB | 216, 7.6 MB | 149, 1.5 MB |

- *Sound:* five minutes take 0.45 s, 0.7 s of processor and a temporary file of 12 MB. Recognizing speech is not in it: there is no model yet.
- *The service* needs up to 122 MB of memory, and the backend 480 MB, also during four uploads of 400 MB at once (2.2 s, 7.6 s of processor).
- *On the disk for a moment:* up to 107 MB of pictures before the choice, for ten minutes of the square video.
- *Several at once* (only tried: the service works on one video at a time). One minute of 1080p each: one takes 1.9 s, two 2.7 s, four 4.6 s, with 3.5, 4.5 and 5.3 processors and 0.2, 0.35 and 0.7 GB.
- *A graphics processor is not used.* *The limits* (3 GB, 4 processors) are no consumption. *Not measured:* what Docker itself and its virtual machine need, the database, a server with Linux, and everything with models.
- The videos are synthetic and change all the time, so the numbers for the pictures are rather high. Prices or capacity must not be calculated from them without measuring real videos on the real machine.

**Keeping it up to date.** The base image is pinned by its digest, and Dependabot proposes newer ones. The packages are the newest of Debian at the time of the build, so a build once a month brings the security fixes of ffmpeg. The service warns if its image is older than 60 days.

**Limits.**
- *The service controls Docker, and that means everything on this computer.* The video and the decoder do not get this power, but a defect in the service itself would. This is accepted for the local development, and the reason why it must not be deployed like this.
- *Containers share the kernel.* A defect in the kernel, or in Docker, can break the isolation. On macOS there is a virtual machine in between; on Linux there is not.
- *The reading of the whole file* for its SHA-256 still runs on the computer, with `/bin/cat`. It does not interpret the content.
- *Docker Desktop on macOS* does not find new files in a directory that has replaced another one of the same name, for example after a backup was restored. The sandbox notices it and lets Docker look again.
- *On Linux* the file of a video has to be readable for everybody, as the backend creates it with the usual `umask` of 022, because the container uses another user. Not tried: SELinux (Fedora, Red Hat), which may forbid the mount, Docker without root rights, and whether 32-bit calls get around the second list on Intel processors (Docker's own list stays in any case).

**Before a deployment** this needs a design and a review of its own: a service with this power must not be reachable. Candidates are a separate service that offers only "decode this video" and holds the right to start containers, jobs of the platform (for example Kubernetes with restricted pods), or stronger isolation such as gVisor.

**Not chosen:** *one container that stays* was faster, but a decoder that was taken over would survive into the next video. *A shared directory* for the files allows planted links. *Limits without a container* (`setrlimit`, sandbox-exec) differ between macOS and Linux and hide neither the network nor the files.

---

## 7. Multimodal RAG and Search Pipeline

Two modes share the same retrieval core. **Baseline mode comes first** and is the reference for every later improvement.

### 7.1 Retrieval modalities

| Modality | Source | Search method | Good for |
|----------|--------|---------------|----------|
| Visual | kept pictures | vector (CLIP text → image space) | "a dog running on a beach" |
| Speech — semantic | ASR transcript | vector (text embedding) | paraphrased spoken content |
| Speech — lexical | ASR transcript | full-text (`tsvector`) | exact spoken words, names |
| On-screen text — semantic | OCR | vector (text embedding) | paraphrased slide/caption content |
| On-screen text — lexical | OCR | full-text (`tsvector`) | exact slide titles, signs, code, numbers |

### 7.2 Baseline retrieval (no LLM)

```mermaid
flowchart LR
    q["query text"] --> enc_v["text → visual space<br/>CLIP text encoder"]
    q --> enc_t["text → text-embedding space"]
    q --> fts["full-text query<br/>PostgreSQL tsquery"]

    enc_v --> s1["vector: visual_embedding"]
    enc_t --> s2["vector: transcript_embedding"]
    enc_t --> s3["vector: ocr_embedding"]
    fts --> s4["full-text: transcript_tsv"]
    fts --> s5["full-text: ocr_tsv"]

    s1 --> fuse["Reciprocal Rank Fusion"]
    s2 --> fuse
    s3 --> fuse
    s4 --> fuse
    s5 --> fuse
    fuse --> merge["merge adjacent segments<br/>into moments"]
    merge --> out["ranked moments<br/>videoId, startMs, endMs, score,<br/>matched modalities"]
```

- **Reciprocal Rank Fusion (RRF)** combines ranked lists from different signals without needing their scores to be on the same scale. Per-modality weights are configurable and tuned on the evaluation set, not guessed.
- Adjacent high-scoring segments of the same video are merged into one moment.
- The fused score only orders the results. It is not a probability that a moment is right, and neither is the similarity of two vectors.
- Each moment reports which modalities matched (e.g. `["ocr", "speech"]`) — useful for debugging and for the demo player.
- Deterministic, cheap, and fully measurable — this is the **baseline**.

### 7.3 Agentic RAG mode (LangGraph)

Used when the client requests an answer, or the query is complex (multiple constraints, comparisons, "first time X happens after Y").

```mermaid
stateDiagram-v2
    [*] --> AnalyzeQuery
    AnalyzeQuery --> PlanRetrieval: intent, filters, sub-queries
    PlanRetrieval --> Retrieve: choose tools / modalities
    Retrieve --> GradeResults
    GradeResults --> RewriteQuery: insufficient AND attempts < max
    RewriteQuery --> Retrieve
    GradeResults --> GenerateAnswer: sufficient
    GradeResults --> Decline: insufficient AND attempts == max
    GenerateAnswer --> CheckAnswer
    CheckAnswer --> [*]: answer + cited moments
    CheckAnswer --> Decline: not supported by the cited moments
    Decline --> [*]: outcome + related moments, no answer
```

*Changed on 2026-12-28:* until then the last attempt always led to an answer, also without sufficient evidence. Now it leads to `Decline`. The outcomes are listed in Section 17.11. Asking the user back (P3) would leave from `AnalyzeQuery`; it is added to the diagram when Phase 5 is planned.

- **Tools** are thin wrappers over baseline retrieval: `search_visual`, `search_speech`, `search_onscreen_text`, `search_hybrid`, `get_video_metadata`. The agent never queries the DB directly.
- **Bounded loop:** a hard maximum number of retrieval attempts and an overall timeout, so cost and latency are predictable.
- **Grounding:** the answer must cite moment IDs returned by tools; uncited claims are rejected by a final check.
- **LLM provider** is accessed behind a single interface; the provider is an open decision. If no LLM is configured, agentic mode returns `503` and baseline mode still works.

### 7.4 Search request flow

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant B as backend
    participant A as ai-service
    participant DB as PostgreSQL

    C->>B: POST /api/v1/search {query, mode, topK, filters}
    B->>B: validate, resolve filters against core.videos
    B->>A: POST /v1/search {query, mode, topK, videoIds?}
    A->>DB: vector + full-text queries (retrieval schema)
    opt mode = agentic
        A->>A: LangGraph loop (LLM + tools)
    end
    A-->>B: {moments[videoId, startMs, endMs, score, modalities], answer?}
    B->>DB: enrich with titles, drop deleted videos (core schema)
    B->>B: add playbackUrl per moment
    B-->>C: 200 {moments[videoId, playbackUrl, startMs, endMs, ...], answer?}
```

---

## 8. Video Playback and Demo Player

### 8.1 Content endpoint with HTTP Range

`GET /api/v1/videos/{videoId}/content` streams the stored file.

- **Range requests** let a browser `<video>` element seek without downloading the whole file. *How it works:* the browser sends `Range: bytes=1000000-`; the server answers `206 Partial Content` with `Content-Range: bytes 1000000-2499999/2500000` and only those bytes.
- Successful responses (`200`, `206`) always include `Accept-Ranges: bytes`, `Content-Type` (from the stored metadata) and `Content-Length`. A problem response carries none of the media headers (Section 11.7).
- No `Range` header → `200` with the full body. Unsatisfiable range → `416 Range Not Satisfiable` with `Content-Range: bytes */<size>`.
- Single ranges are required; multi-range requests may be answered with the full content (allowed by HTTP).
- Spring MVC has built-in Range handling for `Resource` responses. It was checked against the Spring version in use and found unsuitable as it is (a `416` that carries the whole file, multipart answers, no distinction between malformed and unsatisfiable). The implemented endpoint reads the `Range` header itself and lets Spring only copy the bytes; the exact rules and the reasons are in Section 11.7.
- Any video that exists in `core.videos` (whatever its indexing status) can be played; unknown or deleted IDs return `404`. The storage key is looked up from the DB, never taken from the URL.
- Files are streamed, never loaded into memory.

### 8.2 Playback data in search results

Each moment in `POST /api/v1/search` responses contains:

```json
{
  "videoId": "6f1c…",
  "title": "Lecture 3",
  "playbackUrl": "/api/v1/videos/6f1c…/content",
  "startMs": 125000,
  "endMs": 133000,
  "score": 0.0312,
  "matchedModalities": ["ocr", "speech"]
}
```

- `playbackUrl` is relative to the backend's base URL and is built by the backend (ai-service knows nothing about URLs).
- Clients seek using `startMs`/`endMs`. (A client may also append a media-fragment `#t=125,133`; browsers support the start time reliably, the end time less so, so the demo player enforces the end itself.)

### 8.3 Minimal demo player

Purpose: demonstrate timestamp-based navigation end-to-end, not to be a product UI.

- **Plain static HTML + JavaScript**, served by the backend from `src/main/resources/static/` — no frontend framework, no build step, no extra service, no CORS setup.
- Features: query box → calls `/api/v1/search` → list of moments (title, `mm:ss–mm:ss`, matched modalities) → clicking a moment loads its `playbackUrl` into an HTML5 `<video>`, sets `currentTime = startMs / 1000`, plays, and pauses at `endMs`.
- Optional: an upload form and video status list, if useful for demos.

```mermaid
sequenceDiagram
    autonumber
    actor U as User
    participant P as Demo player (browser)
    participant B as backend

    U->>P: type query
    P->>B: POST /api/v1/search
    B-->>P: moments[videoId, playbackUrl, startMs, endMs]
    U->>P: click moment
    P->>B: GET playbackUrl (Range: bytes=0-)
    B-->>P: 206 Partial Content
    P->>P: currentTime = startMs / 1000
    P->>B: GET playbackUrl (Range: bytes=N-) while seeking
    B-->>P: 206 Partial Content
    P->>P: pause when currentTime ≥ endMs / 1000
```

---

## 9. Offline Neural Network Training and Inference

### 9.1 Principle: baseline first

1. Build an **evaluation set** (public moment-retrieval benchmark data and/or a small hand-labelled set of our own videos with query → time span labels, including queries that target on-screen text).
2. Measure the **baseline** (Section 7.2) on it, overall and per modality.
3. Only then train a custom model, and adopt it **only if it beats the baseline** on the held-out set.

All reported metrics come from real runs, stored with the run's config. **No benchmark numbers are written in docs before they are measured.**

### 9.2 Metrics

| Task | Metrics |
|------|---------|
| Segment retrieval | Recall@K, MRR, nDCG@K |
| Moment localization | Recall@1 at IoU ≥ 0.5 and ≥ 0.7, mean IoU |
| System | p50/p95 search latency, indexing time per video-minute (per step, incl. OCR) |

*IoU (Intersection over Union)* measures how much a predicted time span overlaps the ground-truth span.

### 9.3 Model role

The custom network is a **moment-retrieval / re-ranking model**: given a query embedding and the precomputed per-segment features (visual, transcript, OCR), it predicts relevance per segment and refines start/end boundaries. Exact architecture is decided after the baseline exists.

### 9.4 Training → inference flow

```mermaid
flowchart LR
    subgraph offline["Offline - training/ CLI, local machine"]
        ds[("datasets<br/>data/ - not in git")] --> feat["feature extraction<br/>same code as app/ml"]
        feat --> cache[("feature cache<br/>data/features/")]
        cache --> train["train"]
        train --> eval["evaluate vs baseline<br/>on held-out split"]
        eval --> art[("model artifact<br/>models/name/version/<br/>weights + manifest.json")]
    end

    subgraph online["Online - ai-service"]
        load["load at startup<br/>if enabled in settings"] --> rerank["re-rank / refine stage<br/>after baseline retrieval"]
    end

    art -->|"promote manually<br/>after comparing metrics"| load
```

- **Manifest** (`manifest.json`) stores model version, training config, dataset version, metrics, and a weights checksum. The service refuses to load weights whose checksum does not match.
- Weights live under `models/` (git-ignored). Sharing them later uses external storage, not git.
- Inference is **optional and feature-flagged**; if the model is disabled or fails to load, search falls back to baseline.
- Reproducibility: fixed random seeds, pinned dependencies, config files committed, data split files committed (IDs only, not data).
- Experiment tracking tool (e.g. MLflow) is deferred until runs become hard to compare manually.

---

## 10. Database Ownership and File Storage

### 10.1 One PostgreSQL instance, two schemas, strict ownership

| Schema | Owner (only writer) | Tables (initial) | Migrations |
|--------|---------------------|------------------|-----------|
| `core` | backend | `videos`, `ingestion_jobs`, `folders`, `video_thumbnails`, `video_storage`, `unattached_files` | Flyway (in backend) |
| `retrieval` | ai-service | `index_jobs`, `thumbnails`, `visual_evidence`, `analysis_runs`, `spoken_parts`, `picture_texts`, `picture_vectors`, `job_analyses`, `search_indexes`, `index_analyses`, `active_indexes`, `job_indexes`, `segments`, `text_vectors` | Alembic (in ai-service) |

- Each service connects with its **own DB user** that has write access only to its schema.
- **No cross-schema joins or foreign keys.** Services refer to each other's data only by `video_id` / `job_id` (UUIDs), and talk through REST.
- One instance keeps local development simple; separate schemas + users keep the boundary enforceable and allow splitting into two databases later.

```mermaid
erDiagram
    VIDEOS ||--o{ INGESTION_JOBS : has
    VIDEOS {
        uuid id PK
        text title
        text storage_key
        text content_type
        bigint size_bytes
        bigint duration_ms
        text status "UPLOADED, PROCESSING, INDEXED, FAILED"
        timestamptz created_at
    }
    INGESTION_JOBS {
        uuid id PK "jobId - idempotency key"
        uuid video_id FK
        text status "PENDING, SUBMITTED, PROCESSING, SUCCEEDED, FAILED"
        int submit_attempts
        timestamptz next_attempt_at
        text last_error
        timestamptz submitted_at
        timestamptz created_at
        timestamptz updated_at
        bigint accepted_order UK "given by the database"
    }
    VIDEOS ||--o| VIDEO_THUMBNAILS : has
    INGESTION_JOBS ||--o| VIDEO_THUMBNAILS : "came from"
    VIDEO_THUMBNAILS {
        uuid video_id PK, FK
        uuid job_id FK "a job of the same video"
        bytea jpeg "at most 1 MB"
    }
    VIDEO_STORAGE ||--o{ UNATTACHED_FILES : contains
    VIDEO_STORAGE {
        uuid id PK "also in the file .storage-id"
        boolean is_only_row UK
    }
    UNATTACHED_FILES {
        text storage_key PK "no FK: no video refers to it"
        uuid storage_id FK
        text state "UPLOADING, TO_DELETE"
        timestamptz created_at
    }
    INDEX_JOBS {
        uuid id PK "same jobId from backend"
        uuid video_id "logical ref, no FK"
        text storage_key
        text status "QUEUED, RUNNING, SUCCEEDED, FAILED"
        text current_step
        int attempts
        timestamptz started_at
        text error_message
        timestamptz created_at
        int duration_ms
        timestamptz retry_at
        text evidence_settings
        int evidence_until_ms
        int_array evidence_missing_seconds
        int attempts_without_progress
        text video_sha256
        bigint accepted_order UK "given by the database"
    }
    INDEX_JOBS ||--o| THUMBNAILS : has
    THUMBNAILS {
        uuid job_id PK, FK
        bytea jpeg "at most 1 MB"
    }
    INDEX_JOBS ||--o{ VISUAL_EVIDENCE : has
    VISUAL_EVIDENCE {
        uuid job_id PK, FK
        int time_ms PK "also the name of the file"
        int observed_until_ms
        int width
        int height
        int size_bytes
        text sha256 "empty for old rows"
    }
    INDEX_JOBS ||--o{ JOB_ANALYSES : has
    ANALYSIS_RUNS |o--o{ JOB_ANALYSES : "is used by"
    JOB_ANALYSES {
        uuid job_id PK, FK
        uuid video_id FK "that of the job and of the run"
        text kind PK
        int sound_track PK
        bigint run_id FK "empty if there was nothing to analyse or no model"
        text outcome "empty while it is not finished"
    }
    ANALYSIS_RUNS {
        bigint id PK
        uuid video_id "logical ref, no FK"
        text video_sha256 "empty for old rows"
        text kind
        int sound_track
        text source "SHA-256 of what was analysed"
        text model_name
        text model_version
        text model_settings
        boolean is_simulated
        text method
        int dimensions "only for vectors"
        int batch_count
        int batches_done
        boolean is_complete "calculated by the database"
        int_array missing_seconds
    }
    ANALYSIS_RUNS ||--o{ SPOKEN_PARTS : has
    SPOKEN_PARTS {
        bigint run_id PK, FK
        int batch_number PK
        int position PK
        int start_ms
        int end_ms
        text text
    }
    ANALYSIS_RUNS ||--o{ PICTURE_TEXTS : has
    PICTURE_TEXTS {
        bigint run_id PK, FK
        int time_ms PK
        jsonb lines "text, confidence"
    }
    ANALYSIS_RUNS ||--o{ PICTURE_VECTORS : has
    PICTURE_VECTORS {
        bigint run_id PK, FK
        int time_ms PK
        int dimensions FK
        vector embedding
    }
    ANALYSIS_RUNS ||--o{ TEXT_VECTORS : has
    TEXT_VECTORS {
        bigint run_id PK, FK
        text text_sha256 PK "of the prepared text"
        int piece_count "empty if there were too many"
        int dimensions FK
        vector embedding "empty if there is a problem"
        text problem "TOO_LONG, NO_DIRECTION"
    }
    INDEX_JOBS ||--o{ SEARCH_INDEXES : builds
    SEARCH_INDEXES {
        bigint id PK
        uuid video_id FK
        text video_sha256
        text identity "unique for each video"
        boolean is_simulated
        uuid job_id FK
        int segment_length_ms
        int segment_overlap_ms
        int method_version
        int_array missing_picture_seconds
    }
    SEARCH_INDEXES ||--|{ INDEX_ANALYSES : "is made from"
    ANALYSIS_RUNS |o--o{ INDEX_ANALYSES : "is used by"
    INDEX_ANALYSES {
        bigint index_id PK, FK
        text kind PK
        int sound_track PK
        text outcome
        bigint run_id FK "empty if there is no result"
        uuid video_id FK
        text video_sha256 FK
        boolean is_simulated FK
        boolean run_is_complete FK "always true"
    }
    SEARCH_INDEXES ||--o| ACTIVE_INDEXES : "can be"
    ACTIVE_INDEXES {
        uuid video_id PK
        bigint index_id FK
        uuid job_id FK "has published it"
        boolean is_simulated FK "always false"
    }
    INDEX_JOBS ||--o| JOB_INDEXES : has
    SEARCH_INDEXES |o--o{ JOB_INDEXES : "is used by"
    JOB_INDEXES {
        uuid job_id PK, FK
        uuid video_id FK
        bigint index_id FK "empty if nothing was analysed"
        text outcome "empty until the job ends"
    }
    SEARCH_INDEXES ||--|{ SEGMENTS : has
    SEGMENTS {
        bigint id PK
        bigint index_id FK
        int start_ms
        int end_ms
        vector visual_embedding
        text transcript
        tsvector transcript_tsv
        vector transcript_embedding
        text ocr_text
        tsvector ocr_tsv
        vector ocr_embedding
        jsonb ocr_lines "time_ms, text, confidence"
    }
```

(`VIDEOS`/`INGESTION_JOBS` are in `core`; the other tables are in `retrieval`. `core.folders` is described in Section 11.8.)

**Indexes that the job logic depends on:**

- `core.ingestion_jobs (status, next_attempt_at)` — dispatcher scan.
- `core.ingestion_jobs (video_id, accepted_order DESC)` — a video's latest job, and the foreign key (PostgreSQL does not index referencing columns automatically).
- `retrieval.index_jobs (status, created_at)` — worker claim.
- `retrieval.segments (index_id, start_ms, end_ms)`, unique — all segments of one search index; it starts with `index_id`, so a separate index is not needed.
- GIN indexes on `transcript_tsv` and `ocr_tsv` — full-text search.

**`core` constraints (Flyway `V1__create_videos.sql`, `V2__create_ingestion_jobs.sql`, `V4__number_ingestion_jobs.sql`, `V5__create_video_thumbnails.sql`, `V6__record_unattached_files.sql`; folders are in Section 11.8, and the two tables of `V6` in Section 10.5):**

The database repeats the application's validation as a last line of defence, so a bug in one code path cannot store an invalid row. Every constraint has an explicit name, so tests and error handling can identify it.

| Table | Column | Null | Constraint |
|-------|--------|------|------------|
| `videos` | `id` | no | primary key (UUID generated by the backend) |
| | `title` | no | 1–200 characters after trimming; no control characters |
| | `storage_key` | no | unique; format `videos/<lowercase uuid>.(mp4\|webm)` (server-generated keys only) |
| | `content_type` | no | `video/mp4` or `video/webm` (the type detected by the server) |
| | `size_bytes` | no | `> 0` |
| | `duration_ms` | **yes** | `NULL` or `> 0` |
| | `status` | no | `UPLOADED`, `PROCESSING`, `INDEXED`, `FAILED` |
| | `created_at` | no | set by the application's `Clock`; no database default |
| `ingestion_jobs` | `id` | no | primary key; the `jobId` idempotency key |
| | `video_id` | no | foreign key to `videos(id)`, no `ON DELETE` action |
| | `status` | no | `PENDING`, `SUBMITTED`, `PROCESSING`, `SUCCEEDED`, `FAILED` |
| | `submit_attempts` | no | default `0`; `>= 0` |
| | `next_attempt_at` | yes | required while `status = 'PENDING'` |
| | `last_error` | yes | at most 2000 characters |
| | `submitted_at` | yes | — |
| | `created_at`, `updated_at` | no | `updated_at >= created_at` |
| | `accepted_order` | no | unique; always given by the database (*step 2.13b*) |
| `video_thumbnails` | `video_id` | no | primary key: one picture for each video at most |
| | `job_id` | no | together with `video_id` a foreign key to a job of the same video, no `ON DELETE` action |
| | `jpeg` | no | 5 to 1,000,000 bytes that begin and end like a JPEG |

- **Which job of a video is the latest** (*changed in step 2.13b; before, it was the one with the latest `created_at`*) is decided by `accepted_order`, a number that the database gives, as in `retrieval.index_jobs`. A clock can go back, and then the old job stayed the latest one. `V4` numbers existing jobs in the order that they had until then, so no video gets another latest job.
  - The numbers can have gaps, after a rollback for example. Only their order matters.
  - The number is given when the row is inserted, not when it is committed. If two jobs are added to one video at once, the one with the smaller number can be committed last. **So whoever adds a further job to a video has to lock the video first (rule for step 2.17).** Today only the upload adds jobs, one for each new video.
  - The ai-service numbers jobs too, in the order in which they arrive there. The two orders agree if a new job is only created after the previous one of the video has ended (rule for step 2.17).

- Status transitions are not enforced by the database. They belong to the domain model (Phase 1 step 1.2); the database only rejects unknown values.
- Without an `ON DELETE` action, the database refuses to delete a video that still has jobs. The deletion service deletes the jobs first (Section 11.10).
- `REVOKE ALL ... FROM PUBLIC` on all tables. Only the owner, `backend_app`, can access them; `ai_app` has no `USAGE` on schema `core`. `CoreSchemaMigrationTest` checks this from both roles.
- **Adjustment to the original requirements (Phase 1):** `duration_ms` stays `NULL` in Phase 1. Reading the duration, and validating codecs, needs a media decoder (e.g. ffprobe); both are deferred to the processing phase. Phase 1 only identifies the container format from the file's header (see 10.3).
- **Domain rules beyond the database.** The domain model (`video.domain`, `ingestion.domain`) enforces every constraint above, plus four rules the database does not check:
  - a video's storage key is exactly `videos/<its id>.<its format's extension>`, so two videos never share a file;
  - a title needs at least one visible character (a title of only no-break or zero-width spaces is rejected);
  - `SUBMITTED`, `PROCESSING` and `SUCCEEDED` jobs have a `submitted_at`, because they can only be reached through an accepted submission.
  - text (`title`, `last_error`) must be valid Unicode: PostgreSQL rejects NUL, and the JDBC driver silently stores an unpaired surrogate as `?`. Both behaviours were verified against the database; code that records a remote error message sanitizes it first.

  The domain is therefore never looser than the database. `DomainSchemaAlignmentTest` checks both directions. The control characters the title rule rejects (U+0000–U+001F, U+007F–U+009F) are exactly those `[[:cntrl:]]` matches in the database's `en_US.utf8` locale; `CoreSchemaMigrationTest` pins this, so a different locale would be noticed.
- **Titles and remote error text stay out of `toString()`.** `VideoTitle.toString()` returns `VideoTitle[hidden]`, so a `Video`, or anything that holds one, never prints a title, and `IngestionJob.toString()` leaves out `lastError`. No code logs these objects today; the rule keeps user text out of any log line or exception message that prints one later. `ValidatedVideoUpload` already left the title out, and `UploadRequestParts`, which holds the title as the client sent it, does the same.
- **Persistence mapping (backend).** Each table has a JPA entity in `infrastructure`, separate from the domain record, and a mapper between them:
  - **Enums as text:** entities keep `status` and `content_type` as their stored text, and the mapper converts them. An unknown stored value is a data error.
  - **Microsecond timestamps:** the mapper truncates timestamps to microseconds (`timestamptz` precision), so what is stored is exactly what reads back. Services take `now` from a clock that ticks in microseconds (Phase 1 step 1.6), so the objects they create equal what they later read.
  - **Insert-only adapters:** they call `EntityManager.persist`, not Spring Data's `save`. With pre-generated ids and no version field, `save` would call `merge` and overwrite a row with the same id; `persist` makes a duplicate id fail.
  - **Flush on add:** `add` flushes, so a constraint violation is raised by `add` inside the transaction (a known rollback), not at commit.
  - **Transactions:** adapter methods join the caller's transaction (`REQUIRED`), so the upload can add a video and its job in one transaction. An exception from an adapter method marks the caller's transaction rollback-only, so it is a known rollback. `add` needs a read-write transaction: inside a read-only one, PostgreSQL refuses the insert. Without the explicit flush, the insert would be silently skipped.
  - **Exception translation:** `@Repository` translates errors to Spring's `DataAccessException` types (duplicate id → `DataIntegrityViolationException`; a bad paging argument → `InvalidDataAccessApiUsageException`).
  - **Bounded listing:** a page holds at most `VideoRepository.MAX_PAGE_SIZE` (100) videos; the repository rejects a larger limit, and the listing API uses the same constant.
  - **Ordering:** video listing is `created_at DESC, id ASC`. A video's latest job is the one with the largest `accepted_order`. PostgreSQL orders UUIDs by unsigned bytes (like their text form), unlike Java's signed `UUID.compareTo`.
- No index for listing videos yet. One will be added when listing is measurably slow.

**`retrieval` constraints (Alembic `0001_create_index_jobs.py`, `0002_create_segments.py`, Phase 2 step 2.1):**

- `index_jobs`: the primary key is the backend's job id. `storage_key` follows the same format rule as `core.videos`; `status` is one of the four known values; `attempts >= 0`; a `RUNNING` job has a `started_at`; `error_message` has at most 2000 characters.
- `segments`: `start_ms >= 0` and `end_ms > start_ms`; an index cannot have the same time range twice, while ranges may overlap. *Changed in step 2.12b (`0007_create_search_indexes.py`):* segments belong to a search index and not directly to a video, and `model_version` is gone, because the runs of the index say more.
- The three `vector` columns have no fixed size, because it depends on the models chosen in Phase 3 (decided 2026-12-27). pgvector can build an index only over vectors of one size, so the size is fixed when the models are chosen.
- The two `tsvector` columns are generated by PostgreSQL with the `simple` configuration: words are kept as they are, in any language, so "rotation" does not find "rotations". It is reviewed by measurement in Phase 3.
- `REVOKE ALL ... FROM PUBLIC` on both tables; `backend_app` has no `USAGE` on schema `retrieval`.
- The CHECK rules are written only in the migrations. `app/db/models.py` describes the columns, indexes and unique constraints for SQLAlchemy, and a test fails if the two disagree.

**Notes:**

- `ocr_lines` keeps each different line of a segment with the time of the first picture that shows it (`time_ms`) and its confidence; every line of every picture stays in `picture_texts`. Search uses the aggregated `ocr_text` / `ocr_tsv` / `ocr_embedding`.
- `transcript_embedding` and `ocr_embedding` may be `NULL` (no speech / no on-screen text); such segments are simply absent from that modality's ranked list.
- Vector dimensions depend on the chosen encoders and are saved with each run. Changing encoders means another run and another index.
- Vector indexes (HNSW/IVFFlat in pgvector) are added once data volume makes exact search slow — measured, not assumed.
- Full-text configuration (language) is an open decision; `simple` is a safe default for mixed-language OCR text.

### 10.2 File storage

- **Phase 1:** a local directory, `VIDEO_STORAGE_DIR` (`app.video-storage.dir`), default `../data/storage`, which is `<repo>/data/storage` (git-ignored) when the backend starts from `backend/`. A relative path depends on the working directory; the resolved path is logged at startup. Backend writes and streams; ai-service will mount it **read-only**.
- Layout: `videos/<uuid>.<ext>` holds complete files only, one per storage key; `.incoming/<random uuid>.part` holds files while they are written; `.requests/` is where Tomcat receives uploads (Section 10.3); `.lock` reserves the directory for one backend, and `.storage-id` ties it to its database (Section 10.5).
- Files are addressed by an opaque **storage key** (e.g. `videos/<uuid>.mp4`), never by user-supplied paths (prevents path traversal). The adapter also checks that the resolved path stays inside `videos/`.
- Backend accesses storage through the `VideoFileStorage` port (`store`, `open`, `delete`), so moving to S3-compatible storage (e.g. MinIO locally) later changes only one adapter — playback would then use pre-signed URLs or keep proxying through the backend.
- **The port is in `application`, not `domain`:** `open` returns Spring's `Resource`. The content endpoint does not hand that resource to Spring MVC: its own code selects the byte range and reads it from the resource (`RequestedRange`, `StoredBytes`), and Spring only copies the resulting stream, because Spring's built-in Range handling turned out to be unsuitable (Sections 8.1 and 11.7). The domain stays free of Spring.

**How `LocalVideoFileStorage` stores a file:**
1. Streams the content through a fixed 64 KiB buffer into a new temporary file in `.incoming/` (`CREATE_NEW`, which never follows a symbolic link). The whole video is never in memory.
2. Reads at most `maxBytes + 1` bytes: one byte past the limit is enough to detect it, and the arithmetic cannot overflow. Empty content is rejected. Every buffer is written fully, even if the channel writes it in parts.
3. Asks the operating system to flush the data to the device (`FileChannel.force`, an fsync).
4. Publishes it with a **hard link** to `videos/<key>`. Creating a link is atomic and fails if the name is taken, so a partial file is never visible under a key and an existing file is never overwritten. `ATOMIC_MOVE` is not used: on both Linux and macOS it silently replaces an existing target (verified with a probe on both systems).
5. Asks the operating system to flush the directory `videos/` too (*added on 2026-12-30*). The new name is part of the directory, not of the file, so flushing the file alone is not enough: `fsync(2)` says so, and it was seen (see *Durability* below).
6. Removes the temporary name.

On a failure it removes only files that this call created. If step 5 fails, the published file is removed again, but only if it still is the same file as the temporary one, so a file that another operation stored under this name stays.

**Startup checks (fail fast; the messages never echo the configured value, but an I/O failure is attached as the cause and its text names the directory, as the startup log line of Section 14.2 does):** the root is created if missing and resolved with `toRealPath()` (the root itself may be a symbolic link, chosen by the operator). `videos/` and `.incoming/` must be real directories, not symbolic links, and a probe file must be linkable from `.incoming/` into `videos/`. This proves the directory is writable and supports hard links between the two directories. The root and `videos/` are also flushed once: it makes newly created directories durable, and a system that cannot do it (Windows, for example) is refused at the start and not after a whole upload.

**Failures:** `VideoStorageException` (unchecked), with `VideoFileTooLargeException` (limit exceeded) and `VideoUploadReadException` (the caller's stream failed, so not a storage fault; in the HTTP upload that stream is the container's temporary copy of the file part, and a client disconnect is a multipart failure instead, Section 11.5) as subclasses. Messages name at most the storage key. Causes, and a returned `Resource`'s description, may contain absolute paths, so client responses are built only from fixed texts and typed values.

**Limits (threat model: bugs and malformed keys, not a local attacker who can write to the storage directory):**
- **Check, then use:** `open` checks with `NOFOLLOW_LINKS` that the entry is a regular file, then returns a resource that opens it later. A process that can write to the directory could swap the file in between. Only the backend writes there.
- **Durability:** once `store` has returned, the file's data and its name are flushed. Until 2026-12-30 the name was not: in a simulated power cut (a copy of a mounted disk image, without unmounting) a video that had just been stored was gone every time, on ext4 and on APFS, while its row would have been safe in PostgreSQL. With step 5 it was there every time. This was no real power cut, and a disk that acknowledges writes it has only cached is not covered. On macOS, Java's `force` asks for `F_FULLFSYNC`, which plain `fsync` does not do there. The cost: about 3.5 ms for each upload on the developer's Mac.
- **Not flushed:** the name of the root itself in the directory above, if the backend had to create it. After a `delete` the directory is flushed (*since step 2.13d*), so a deleted file does not come back after a power cut.
- If the file of a failed upload cannot be removed, an error with its storage key is logged.
- **Leftovers in `.incoming/`:** a file is left there if the process is killed while writing, or if removing the temporary name fails. When that happens after the link was created, the leftover is a second name of the stored file; `delete` removes it too. Otherwise the next start does (Section 10.5).
- **A full disk stops everything, not only uploads.** Tried on 2026-12-30 with throwaway containers. An upload fails cleanly: no file and no temporary file stay. PostgreSQL is worse off: when the disk with its write-ahead log (WAL) is full, it stops, and it cannot start again until there is room. After room was made and it was started, all 11 pictures whose storing had been confirmed were there and complete. Videos and the database share one disk on a development computer, so uploads can cause this. Since stage A2 uploads leave a reserve free (Section 10.6), and so do the evidence files of the ai-service (Section 6.3). Other programs can still fill the disk.
- `delete` removes whatever entry is under the key; on a symbolic link it removes the link itself, never its target.
- Upload limits (max size, allowed container types) are enforced by backend before writing. Codec validation is deferred to the processing phase (see the adjustment in 10.1).

### 10.3 Upload validation (backend)

`VideoUploadValidator` (application layer, plain Java) runs before anything is stored. Checks, cheapest first, so an invalid title or type reads no content:

1. **Title:** `VideoTitle`'s rules, reused as they are, never duplicated.
2. **Declared content type:** must be `video/mp4` or `video/webm`. Letter case, surrounding spaces and parameters (`; codecs=...`) are ignored.
3. **Not empty.**
4. **Container format** from the first 4 KiB (`VideoFormatDetector`):
   - **MP4:** the first box is `ftyp`. Its size, read as an unsigned 32-bit number, is at least 16, fits inside the prefix, and leaves the compatible-brands area a multiple of 4 bytes. The **major brand** is one of `isom`, `iso2`, `iso4`, `iso5`, `iso6`, `mp41`, `mp42`, `avc1`, `dash` (video brands registered at mp4ra.org). Compatible brands are ignored: an audio-only M4A file lists `isom` among them (checked with a real file).
   - **WebM:** an EBML header (RFC 8794) that fits inside the prefix, with exactly one DocType equal to `webm` (trailing 0x00 bytes allowed). The parser is bounded. Unknown sizes, children ending outside the header and invalid length markers reject the file; malformed input never throws.
5. **Declared = detected.** Otherwise the upload is rejected. The stored `content_type` is the detected format.

Rejections are `VideoUploadRejectedException` with a reason: `INVALID_TITLE`, `UNSUPPORTED_CONTENT_TYPE`, `EMPTY_FILE`, `UNRECOGNIZED_CONTENT`, `CONTENT_TYPE_MISMATCH`. Messages are fixed texts and never contain the submitted title, type or content. A read failure is `VideoUploadReadException`. The file name and extension are never used.

**What the signature check proves, and what it does not:** it is an initial identification of the container, not a validation of the video and not a complete security control. A match proves only that the file starts like an MP4 or WebM file. It does not prove:
- that the rest of the file is valid or complete, or that it is not also another format (a polyglot);
- that it contains video at all: an MP4 with the `isom` brand can be audio-only;
- that its codecs play in a browser;
- that it is safe for a decoder.

WebM is a subset of Matroska in the same EBML container; the DocType is the only difference visible in the header. So a Matroska file renamed to `.webm` is rejected, but a `webm` DocType says nothing about the codecs. The file stays untrusted input: real validation happens when ai-service decodes it. Playback (step 1.9, Section 11.7) sends the stored content type with `X-Content-Type-Options: nosniff`, so a browser does not guess another type from the content.

**Deliberate MVP policy, which may reject valid files:**
- The declared type must match the content. A client that sends `application/octet-stream`, for example `curl` without `;type=video/mp4`, is rejected.
- Only the listed MP4 major brands are accepted. A valid MP4 with another major brand, or one whose `ftyp` box is not first, is rejected.
- An EBML header larger than 4 KiB is rejected.

**Streams and memory:** the caller opens and closes the upload stream. The validator reads at most 4 KiB (`readNBytes`, which keeps reading across partial reads) and returns a stream that replays those bytes and then continues with the caller's stream, so no byte is lost. `SequenceInputStream` closes each inner stream once it reaches its end (checked in the JDK source), so the caller's stream is wrapped to ignore `close()`: the caller stays its only closer.

**Size limits, one setting:** `VIDEO_MAX_UPLOAD_SIZE` (`app.video-upload.max-size`), default `1GB`. The units are binary: 1 GB = 1,073,741,824 bytes. The allowed range is 1 MB to 10 GB. `VideoUploadConfiguration` derives the servlet `MultipartConfigElement` from it. Spring Boot creates its own only when none is defined, so `spring.servlet.multipart.*` sizes are not used. The multipart resolver is our own too, for one reason: it never receives a body for the error page (Section 11.3):
- file part limit: the upload limit;
- request limit: the upload limit plus 1 MiB, for boundaries, part headers (Tomcat default 512 bytes each) and the title field;
- size threshold 0: file parts always go to a temporary file, never to memory. *Since step 2.13c* it is in `.requests/` in the storage directory, so both copies of an upload are on the same disk; before, it was in Tomcat's own temporary directory, which has another name at every start. The upload is therefore written to disk twice (temporary file, then video storage).

Tomcat enforces these limits while parsing, on the bytes it actually receives. The validator does not check size. `VideoFileStorage.store` enforces the limit again on the complete content, including the replayed prefix. Tomcat also limits text fields to `maxPostSize` (2 MiB by default) and a request to 50 parts. Step 1.7 verifies the multipart limits with real HTTP requests: a large file, a large text field, and cleanup of temporary files.

### 10.4 Upload service: file and database consistency (backend)

`UploadVideoService` (application layer, plain Java, wired by `UploadVideoServiceConfiguration`) orchestrates an upload and adds no rules of its own: validation is `VideoUploadValidator`'s, storage `VideoFiles`' (Section 10.5), the rows' invariants the domain's. It depends on ports and on Spring's `PlatformTransactionManager` interface, never on JPA or the local storage adapter.

```
upload(title, contentType, stream)
 0. guard: an active transaction already exists → IllegalStateException (nothing read)
 1. validate                                  no transaction, no connection
 2. new VideoId, JobId, StorageKey            server-generated
 3. size = files.store(key, stream, VIDEO_MAX_UPLOAD_SIZE)
      note UPLOADING                          a short transaction of its own
      write the file                          no transaction, no connection
    ── until commit: failure before begin → delete; inside the transaction → rollback, then delete only if the rollback succeeded ──
 4. now = clock.instant()                     the same instant for both rows
 5. begin a new transaction (PROPAGATION_REQUIRED, checked to be new)
      files.attach(key)                       removes the note; if it is not there: roll back, fail
      videos.add(UPLOADED) → flush            the SQL runs; nothing is visible yet
      jobs.add(PENDING)    → flush
      rollback-only?  → roll back, fail
 6. commit                                    any failure here = unknown outcome
 7. return {videoId, jobId, UPLOADED}         only after commit returned
```

**Transactions:**
- No transaction is open, and no connection is held, while the client's bytes are validated and written: a slow 1 GB upload never ties up a pooled connection (tested with the Hikari pool's active-connection count).
- Flush is not commit: each repository `add` flushes, so constraint errors surface inside the transaction, but nothing is visible or durable until COMMIT.
- **Never joins an outer transaction.** Joined, its commit would be a no-op and the caller could still roll back after the service reported success. The service checks `TransactionSynchronizationManager.isActualTransactionActive()` before reading anything. If the status it gets is still not a new transaction, it stops before any write and completes the status with `rollback`, as Spring requires; for a joined status that marks the outer transaction rollback-only and never commits it.
- **Rollback-only is checked before commit.** Spring's `commit` of a status marked rollback-only *locally* rolls back without throwing (`AbstractPlatformTransactionManager#commit`), which would look like success. A marked transaction is rolled back explicitly and the upload fails.
- The commit uses explicit `getTransaction`/`commit`/`rollback` calls rather than `TransactionTemplate`, so the code can tell "failed before COMMIT was sent" from "failed during commit". The rule from the Phase 1 plan is unchanged: the file is written before the transaction.
- `Clock` is a bean (`TimeConfiguration`): UTC, ticking in whole microseconds like PostgreSQL's timestamps, so the instant saved is the instant read back. Tests use a fixed clock.

**When the stored file is deleted.** Only when both hold: this upload created it (its `store` call returned), and nothing of it can be committed: either no SQL of the upload ran yet (the failure came before the transaction began), or its transaction was rolled back successfully without COMMIT ever being sent. A failed rollback is not treated as that proof, as a precaution: what state it leaves the connection in is not verified, so the file is then kept. Whenever the file is kept without proof, its note is kept too, and the next start decides (Section 10.5).

| Failure | Rows | File | Thrown |
|---|---|---|---|
| Validation | none | never written | `VideoUploadRejectedException` |
| Too large, read or write failure, name not made durable | none | the storage removes only its own files | the storage exception |
| The note cannot be written | none | never written | the original failure |
| A file already exists under the key | none | untouched (not this upload's) | `VideoFileExistsException` |
| Clock, domain object, begin | none | **deleted** | the original failure |
| Insert, rollback-only, not a new transaction | none (rolled back) | **deleted** after the rollback succeeded | the original failure |
| …and the rollback fails | not proven | **kept** | the original failure, with the rollback failure as suppressed |
| Any failure once commit was called, whatever its type | unknown | **kept** | a `RuntimeException` becomes `VideoUploadOutcomeUnknownException` (fixed message, the video id); an `Error` propagates unchanged |
| The compensating delete fails | none | deleted at the next start | the original failure, with the delete failure as suppressed |
| Crash between the file write and the commit | none | deleted at the next start | — |
| Crash after the commit, before the response | committed | kept | the client may upload again and create a duplicate |

**Why an unknown commit keeps the file:** a commit can fail after the data was committed: the database's reply can be lost (the Spring Framework reference, chapter "Resilience", section "Combining @Retryable with Other Annotations", describes a committed transaction whose reply was lost, surfacing as `TransactionSystemException`), or an after-commit callback can throw. So the exception type, `UnexpectedRollbackException` included, is not trusted as proof of a rollback. A file that stays until the next start costs only disk space; a row pointing to a deleted file is a broken video.

**What this does not guarantee.** The file system and the database share no transaction, so the upload is **not atomic** across them. The guarantee is one-directional: the service never deletes a file that a committed row may point to. A file without a video can stay until the next start of the backend, which removes it (Section 10.5). There is no automatic retry or idempotency key yet. (*Corrected on 2026-12-30:* this section used to propose a tool that compares `videos/` with `core.videos` and deletes files older than any upload in progress. That is not safe, for example with a restored database.)

**Logs:** a warning for an unknown commit outcome (video id and exception class) or a failed rollback (storage key and exception class), and an error for a failed delete (storage key and exception class). Exception messages are never logged by the service and never returned to clients: database messages can contain row values, and storage causes can contain paths.

### 10.5 Files that no video refers to

> **Status: built.** "Only one backend" and removing the temporary files with step 2.13c, everything else with step 2.13d (2026-12-30).

**The problem, as it was before.** The packaged backend was killed at exact moments, with a throwaway database and storage directory. No video ever lost its file, but files stayed behind, and starting again removed none of them. The next start now removes all of them:

| Moment | What stays | In the log |
|---|---|---|
| The request arrives | Tomcat's temporary file | nothing |
| The file is copied | the `.part` file and Tomcat's temporary file | nothing |
| After the file, before the commit | a complete video without a row | nothing |
| **During the commit of a deletion** | **the video that the user has deleted** | **nothing** |
| The connection is lost during that commit | the same; the user sees `503`, and `404` when trying again | an error that does not name the video |
| The file cannot be removed | the same; the user sees `204` | the storage key |

After a deletion this is a matter of privacy, and not only of disk space.

**Not chosen: comparing the directory with the database and deleting the rest.** It is fast (about 100,000 names in 52 ms), and not safe. When the backend was killed during the commit of an upload, the file had no row at first; within 2.5 s PostgreSQL had finished the commit, and the video was valid. And with an empty, wrong or restored database, every file looks like one that nobody needs. A tool that only *reports* the differences may be added when it is needed.

**Chosen: write it down first.** A table `core.unattached_files` (migration `V6`): the storage key, a state and the time. A row, called a *note* here, means "this file may exist, and no video refers to it".

| State | Meaning | Who may delete the file |
|---|---|---|
| `UPLOADING` | an upload is working on it | nobody |
| `TO_DELETE` | it was decided for good | anybody, at any time, also twice |

Two rules make it safe:
1. A file is deleted only after its note `TO_DELETE` is committed. There is no way back from this state.
2. A video is saved only by the transaction that also removes its note `UPLOADING`. If the note is not there, everything is rolled back.

So a file that may be deleted can never belong to a video. PostgreSQL's lock on the row decides if both happen at once. As a second line of defence, `VideoFiles` asks the database directly before each deletion: is there a note `TO_DELETE`, **and no video with this key**?

**Upload:** (1) a short transaction adds the note `UPLOADING`; (2) the file is written, **without a transaction and without a connection**, as today; (3) a short transaction removes the note and saves the video and its job. After a known failure, the note becomes `TO_DELETE` and the file is deleted as below.

**Deletion:** (1) the transaction that deletes the rows also adds the note `TO_DELETE`; (2) the file is deleted, without a transaction, and the directory is flushed; (3) a short transaction removes the note. If (2) fails, the note stays.

**Recovery, once at every start** (`VideoFiles.finishInterruptedWork`). It runs while the application is being built, before the web server accepts a request. So no upload can be active, and no clock is needed. `UPLOADING` becomes `TO_DELETE`, and every `TO_DELETE` goes through steps 2 and 3 of a deletion. If an old commit is still running in PostgreSQL, the recovery waits for its row for 5 seconds and otherwise leaves the note for the next start. A note that fails is logged by its key; it stops neither the others nor the backend. If the database cannot be reached, the backend does not start at all, and no file is touched.
- *Simpler than planned:* the notes were to be worked through beside the normal work. There are at most as many as uploads and deletions were running when the backend stopped, plus the files that could not be deleted, so the start does not have to wait long.

**The right storage.** Deleting a file that is not there counts as success, otherwise a deletion could not be repeated. On a wrong or missing disk, this would remove the note although the file still exists elsewhere. Therefore:
- The storage directory gets an identifier, a random UUID in the file `.storage-id`, and the database keeps the same one (`core.video_storage`, one row). Every note refers to it with a foreign key (`StorageBinding`, `StorageIdFile`).
- At the start both must be the same, otherwise the backend refuses to start. A database without an identifier takes that of the directory, or both get a new one. A database that holds neither videos nor notes may be connected to another directory, because nothing refers to the old one.
- While the backend runs, `LocalVideoFileStorage` checks before and after each deletion, and after storing a file, that this is still the storage of the start: the same identifier, and `videos/` still the same directory (its number on its device). If the disk was disconnected, or something else is in its place, the deletion fails and the note stays. Both are needed: a copy has the same identifier, and two disks that were prepared in the same way had the same directory number (seen on macOS with two disk images).
- The check at the start waits up to 10 seconds for transactions of the backend before. PostgreSQL may still be committing a deletion, and its note must be seen. If the time is not enough, the backend does not start, and says so.
- **The first start after `V6`** has no identifier to compare. If the database already has videos, at least one of the newest 100 must have its file in the directory, otherwise the backend refuses to start.
- *Limit:* a copy of the directory has the same identifier, so at the start the two cannot be told apart. Do not use both with the same database: each would miss the files of the other.
- **Moving the storage:** stop the backend and move everything, the hidden files too (`cp -r storage/* …` leaves them behind). Without `.storage-id` the backend refuses to start and names the file.
- **If only `.storage-id` is lost** and the videos are all there, nothing has to be deleted. Take the identifier from the database (`SELECT id FROM core.video_storage`) and write it into that file.
- **If the storage is lost for good,** the backend keeps refusing, on purpose: the videos in the database have no files. Restore a backup of both parts. To begin again without the old videos, delete them from the database by hand (`DELETE FROM core.video_thumbnails; DELETE FROM core.ingestion_jobs; DELETE FROM core.videos; DELETE FROM core.unattached_files;`); then any directory is accepted.

**Only one backend (built, `VideoStorageLock`).** At the start, before it changes any file, the backend locks a file `.lock` in the storage directory (`FileChannel.tryLock`) and keeps it until it ends. If it is taken, the backend refuses to start. The port is not enough: a second backend can use another one. Together with the identifier this also covers a second backend with the same database and another directory, unless that is a *copy* of the storage: a copy has the same identifier and a lock of its own.
- The system releases the lock when the process ends, also after `SIGKILL`, so nothing has to be cleaned up (seen on macOS and Ubuntu).
- **The file `.lock` must never be opened anywhere else.** When the same process opens and closes it a second time, the system releases the lock without a word (seen on both; the documentation of Java's `FileLock` warns of it). This is why the identifier is in a file of its own.
- *Limit:* whoever deletes `.lock` while a backend runs makes a second one possible.
- *Limit:* one computer. Several computers, or a network disk, need another solution, for example a lock in PostgreSQL.

**Temporary files and second names.**
- *Built:* Tomcat's temporary files are in a fixed directory inside the storage directory. Before, each start got a new one in the system's temporary directory, and nobody looked into the old ones. Files that earlier versions left there are not found.
- *Built (`StorageDirectories.removeLeftovers`):* after the lock is taken, and before the first request, everything in the two temporary directories is a leftover and is deleted. Nothing can be active then, so no rule about the age of a file is needed. Only names in the form that the backend or Tomcat gives them are deleted. A file that cannot be deleted is logged and does not stop the start.
- *Built:* **a second name keeps the content of a deleted video.** It stays if removing the temporary name of a stored file fails, and in a simulated power cut (ext4, 3 of 3) it was there *again* after a successful upload. After a power cut there is always a start, which removes it. For the other case, a deletion first removes every name in `.incoming/` that is the same file (`Files.isSameFile`), and then the video's own name. This order can be repeated after a crash. The file of an active upload is another file and stays.

**Power cut.** In the same simulation a deleted file was there again (3 of 3), and not if the directory was flushed first (3 of 3). So the note may only be removed after the flush. The price is about 3.5 ms for each deletion on the developer's Mac (Section 10.2).

**If the outcome of a commit is unknown,** nobody guesses. The next start reads the notes, and the database has the answer:

| Commit of | What the backend does now | If it had succeeded | If it had not |
|---|---|---|---|
| the note `UPLOADING` | writes no file; the upload fails | the next start removes the note; there is no file | nothing is left |
| the upload | keeps the file; "outcome unknown", as today | the video exists and the note is gone | the next start deletes the file |
| the change to `TO_DELETE` | does not touch the file | the next start deletes the file | the same |
| the deletion | does not touch the file; the answer is an error, and the video's id is logged | the video is gone, and the next start deletes the file | the video is still there, complete |
| removing the note | nothing; the file is already gone | nothing is left | the next start repeats it without effect |

*Accepted:* the file then stays until the next start. A repeated attempt in between needs a schedule, which the backend does not have before step 2.14.

**Update and going back.**
- The migration `V6` only adds two tables. Existing videos need nothing: they have no note, so no recovery ever looks at their files.
- *Going back to the version before (tried with its jar on a database with `V6`, two open notes and three videos):* it starts, with a warning of Flyway that the schema is newer; it plays, uploads and deletes. It does not know the notes and the identifier: the open notes stay, it writes none of its own, and it also starts with a wrong storage directory.
- *And forward again:* the new version then finished the two open notes, and all videos had their files. A file that the old version left behind by a crash has no note and stays.
- **Do not remove `V6` by hand while there are notes.** The files that they name would stay for good.

**Backup and restore.**
1. *Backup:* stop the backend and the ai-service. Dump the database and copy the storage directory, including `.storage-id`. Keep both together under one date. Then no upload is active, and every note in the backup is right.
2. *Restore:* stop both services, and keep the present database and directory until the result is checked. Restore both parts **of the same date**, and start.
3. *Check:* list the videos without a file and the files without a video. Nothing is deleted automatically.

- **A dump made while the backend was running** can hold the note of an upload that was completed later. A start would delete that file. So before the first start after such a restore, delete the notes `UPLOADING`, and only those.
- **Only the database is older than the files:** files without a row have no note and stay. Videos deleted since then are in the list again, without a file.
- A restore brings back what was deleted after the backup. That is what a backup is, and it matters for a promise to delete (Section 17.7).

**In the code.** `VideoFiles` (application layer) is the only class that stores and deletes files, and knows the notes. `UploadVideoService` and `VideoDeletionService` use it, and `VideoContentService` still only reads, through `VideoFileStorage`. The notes are behind a port with a JDBC adapter (`UnattachedFiles`, `JdbcUnattachedFiles`), like the thumbnails. The identifier is in the infrastructure layer, like the lock. No new dependency, no change of the API. The table for data that the ai-service still has to remove (Section 5.7) stays separate: another receiver, another key, another time.

**Tried with the packaged backend (2026-12-30):** it was killed 21 times while four clients uploaded and two deleted. Of 1,168 confirmed uploads and 553 confirmed deletions, every remaining video had its file, and there was no other file, no note and no second name. 54 notes were found after the crashes. *Earlier, with a prototype,* 75 such starts gave the same result; the additional transaction cost about 0.6 ms for each upload (local container).

**Tests:** `tests/e2e/test_backend_interrupted_files_e2e.py` kills the real backend before and during the commits, cuts the connection to the database, lets a commit finish during and after the next start, takes the storage directory away, exchanges it, kills the recovery itself again and again, updates an installation from before `V6`, and restores a backup into a new database and a new directory. The rules of the notes are in `JdbcUnattachedFilesTest` and `VideoFilesTest`, the identifier in `StorageBindingTest`.

### 10.6 How many uploads, how large and how slow

> **Status: built (stage A2, 2026-12-30).** `UploadCapacity` and `UploadCapacityFilter`; `RequestBodyFilter`; `SlowRequestConfiguration` and `WatchedBody`.

Every request keeps one of Tomcat's 200 threads until its body has arrived, and every upload is on the disk twice for a moment. Before this stage, 210 slow uploads blocked the whole backend, and uploads could fill the disk that PostgreSQL uses too (Section 10.2).

| Rule | Default | Setting | Refusal |
|---|---|---|---|
| Uploads at once | 4 (1 to 50) | `VIDEO_MAX_CONCURRENT_UPLOADS` | `503 TOO_MANY_UPLOADS`, `Retry-After: 10` |
| Disk space that uploads leave free | 5 GB (0 to 10 TB) | `VIDEO_MIN_FREE_DISK_SPACE` | `507 NOT_ENOUGH_DISK_SPACE` |
| All requests with a body at once | 100, half of the threads | – | `503 TOO_MANY_REQUESTS`, `Retry-After: 10` |
| The size of a body has to be known | – | – | `411 LENGTH_REQUIRED` |
| Longest pause of a client | 20 s (1 s to 10 min) | `BACKEND_SLOW_REQUEST_MAX_PAUSE` | `408 REQUEST_TOO_SLOW` |
| Lowest speed | 100 KB/s, checked after each 30 s of waiting | `BACKEND_SLOW_REQUEST_MIN_BYTES_PER_SECOND`, `BACKEND_SLOW_REQUEST_PERIOD` | `408 REQUEST_TOO_SLOW` |

**Before the body.** `RequestBodyFilter` and `UploadCapacityFilter` run after the checks of host and origin, and before anything of the body is read. The second one takes a place and disk space in one step, and gives both back in a `try`-with-resources when the request ends, however it ends. It asks the same `MultipartResolver` as Spring whether a request is an upload, and not the path: Spring receives a multipart body for every address.

**The disk.** An upload reserves **twice** its `Content-Length` (the temporary file and the stored video), beyond the free space to keep. What a running upload has written already is counted twice, as reserved and as no longer free. So the backend refuses a little too early and never too late. Tomcat hands over at most as many bytes as were stated, and a request that names no size is refused, so the real size cannot be larger than the reserved one.
- *Tried with PostgreSQL and the backend on one small disk (1.1 GB):* with a reserve of 300 MB, 11 of 16 uploads were accepted, 425 MB stayed free, and the database went on. When another program filled the disk in the middle of an upload, the upload failed with `500 UPLOAD_FAILED`, left no file and no note, and after there was room again the next one succeeded.
- **This is no guarantee for PostgreSQL.** The reserve only stops *uploads*. Another program, the log of the database itself or the ai-service can still fill the disk.

**Slow clients.** Tomcat can limit only the pause between two pieces. `WatchedBody` also checks the speed, for every request with a body. It stands in front of Tomcat's own reading, because Tomcat receives the parts of an upload without asking any filter.
- *Each period is judged by itself, and not the average since the beginning.* With the average, a client could send 500 MB quickly and then almost nothing for more than an hour.
- *Only the time spent waiting for the client counts.* A slow disk or a sleeping computer is not the client's fault.
- *Still possible:* a client that sends exactly 100 KB/s may keep one of the four places for almost three hours with 1 GB. The other parts of the API are not affected.
- *Tried with the default limits:* 1 GiB in one piece, 40 MB at 1 MB/s and 6 MB at 150 KB/s are accepted; 60 KB/s is refused.

**Bodies in pieces of unknown size ("chunked") are refused,** for every address. Between the pieces Tomcat accepts so much else, without handing anything over, that no speed could be measured: 220 such connections with one byte every 10 s blocked the backend for as long as they liked. No part of the interface needs them.

**If a body was not wanted completely, the rest is not read** (`SlowRequestConfiguration`). The answer is finished, and the connection is closed. Tomcat would otherwise wait for more of the body to keep the connection usable, and a refused client could keep the thread like an accepted one. The price: the client may still be sending, and some programs lose the answer then. *Tried with Chromium, through Vite and directly, with 1 to 1,100 MB:* the browser got the right answer in all 59 refusals. `curl` got it too; Java's `HttpClient`, Python's `http.client` and Node can lose it.

**With 1,200 stalled connections** (uploads without a body and with the beginning of one, small requests, and connections without complete headers) the list of videos and the health checks go on answering (`test_backend_upload_protection_e2e.py`).

**Limits of this protection.** It is made for one computer and its user. There are no accounts, so one client can take all four places, or all hundred. A program on this computer can still block the backend, and none of this comes from a browser that behaves:
- *more connections than Tomcat accepts* (8,192). Headers have a limit for a pause (60 s), and none for the whole;
- *reading slowly:* 220 clients that hardly read a video kept all threads. Nothing limits downloads yet;
- *requests that Tomcat answers itself* before any of our code runs, such as `OPTIONS *`, with a body that never comes: up to 20 s for each.

 Before other people use the backend, it needs a login and limits for each user (Section 17.7).

---

## 11. REST API Communication

### 11.1 Public API (backend)

| Method | Path | Purpose | Success |
|--------|------|---------|---------|
| `POST` | `/api/v1/videos` | Upload a video; video + job committed, dispatch happens in background (Section 11.5) | `201` `{videoId, jobId, status}` + `Location` |
| `GET` | `/api/v1/videos` | List videos (paginated, Section 11.6) | `200` |
| `GET` | `/api/v1/videos/{id}` | Video details, status, `playbackUrl`, latest job status (Section 11.6) | `200` |
| `GET`, `HEAD` | `/api/v1/videos/{id}/content` | Stream video; supports `Range` (Section 11.7) | `200` / `206` (`416` unsatisfiable range, `400` malformed) |
| `DELETE` | `/api/v1/videos/{id}` | Delete video (and request index removal) | `204` (`409` while processing) |
| `POST` | `/api/v1/search` | Search moments (`mode`: `baseline` \| `agentic`) | `200` `{moments[], answer?}` |
| `GET` | `/` | Static demo player | `200` |

**Status (note added 2026-12-22, step 1.10):** the first four rows are implemented (Phase 1), and `DELETE` since step 1.13 (Section 11.10; the index removal comes with Phase 2). Moving (Section 11.8) and renaming (Section 11.11) a video were added later and are described there. `POST /api/v1/search` and the demo player are design for later phases and do not exist.

### 11.2 Internal API (ai-service) — not exposed outside the Docker network

| Method | Path | Purpose | Success |
|--------|------|---------|---------|
| `POST` | `/v1/index-jobs` | Persist job, then accept. Idempotent by `jobId`. The `storageKey` must be the file of that `videoId`. | `202` `{jobId, status, currentStep, durationMs, error}`; `409` on same `jobId` with different payload |
| `GET` | `/v1/index-jobs/{jobId}` | How far the job is, and whose it is (*extended in step 2.13a*) | `200` `{jobId, videoId, status, currentStep, durationMs, hasThumbnail, error}`; `404 JOB_NOT_FOUND` (backend resubmits) |
| `GET` | `/v1/index-jobs/{jobId}/thumbnail` | The chosen picture (Section 11.9; *step 2.13a*) | `200` `image/jpeg`, at most 1,000,000 bytes; `404 THUMBNAIL_NOT_AVAILABLE` if the job has none; `404 JOB_NOT_FOUND` |
| `DELETE` | `/v1/videos/{videoId}/segments` | Remove a video's index (idempotent) | `204` |
| `POST` | `/v1/search` | Run baseline or agentic search | `200` `{moments[videoId, startMs, endMs, score, matchedModalities], answer?}` |
| `GET` | `/health` | Liveness only — never touches the database | `200` |
| `GET` | `/health/ready` | Readiness: the database is reachable and, if this service runs a worker, the worker is alive (later: models loaded). *Alive* does not mean that it gets further: a job that hangs is not noticed. The job API still accepts jobs while the worker is `DOWN`. No error details in the body | `200` / `503` |

**What the backend makes of an answer about a job** (`AiServiceJobClient`, step 2.13a). It only asks and does not try again. Only `VideoThumbnailService` uses it so far (step 2.13b), and nothing starts that by itself yet (step 2.16).

| Answer | Result |
|---|---|
| `404` with the code `JOB_NOT_FOUND` | `AiServiceJobUnknownException` |
| `404` with the code `THUMBNAIL_NOT_AVAILABLE`, for a thumbnail | no thumbnail, which is not a failure. This is also the answer if it was removed after `hasThumbnail` was `true` |
| any other `404`, such as an address that does not exist | invalid answer. The status alone does not say what is missing |
| `5xx`, no connection, a timeout, a body that ends too early | unavailable: trying again later may help |
| another job or another video, an unknown status, another content type, a body above the limit, bytes that do not begin and end like a JPEG | invalid answer |

- A thumbnail has no identity in its answer. It belongs to the job through the address and the primary key in the database, so ask for the state first: that shows the video.
- If the picture is replaced between the two questions, the new one is sent, always as a whole: it is one row.
- The signature shows another kind of file or one that was cut off. It does not show that the picture is valid.

> **Acceptance requirement of step 2.16, before anything asks automatically:** a question that gets an *established* database connection hangs if the database stops answering without closing it. `statement_timeout` does not help, because the server applies it. Measured with a frozen database and 15 questions at once: 9 got `503` in time, because opening a connection is limited; 6 got nothing within the 5 s after which the backend gives up. One connection was still in use then, and `/health` still answered. When the database came back, so did the service. *Not measured, expected:* if the network cuts a connection without notice, its question can hang until the operating system gives up, which can take very long, and keeps one of the ten connections of the pool, which the worker uses too. A poller that asks again and again could use up all of them. The way out has to be decided with that step, for example time limits for TCP in the connection settings.
>
> **The same limit is missing in the backend, and is an acceptance requirement of step 2.14** (*found on 2026-12-30*): with its own database frozen, a request for the list of videos got no answer in 40 s. The PostgreSQL driver has no time limit for an answer by default (`socketTimeout`). The dispatcher is the first part that asks the database by itself.
>
> **Must be decided in the same step 2.16:** Java's own `HttpClient` does not close a connection if it cannot read the *head* of an answer, for example because something else than an HTTP server listens at the address, or because of a bad status line, a space in a header's name or a head that is too large. Investigated on 2026-12-29 with ten broken answers, 30 times each, without Spring:
> - Every such answer left one socket open, in Java 11, 17, 21, 25, 26, 27 and an early build of 27. After 90 s and many garbage collections all were still open; they are released when the client itself is closed or given up. Answers that are cut off, errors, and broken *bodies* leave none.
> - The cause is in `Http1Response.HeadersReader.handle`: it reports the failure and does not close the connection, in Java 21 and in the present development version. [JDK-8369595](https://bugs.openjdk.org/browse/JDK-8369595) corrects one case only, a `Content-Length` that is no number, and only in Java 27. No report of the general case was found.
> - The health check of the backend is affected in the same way, and always was: 30 checks of such a server left 30 sockets. The real ai-service never sends such an answer, and nothing asks regularly today. A poller with a wrong address would lose one socket with every question, until the process has none left.
>
> No workaround was built. For step 2.16: pause longer after each such failure, and decide by measurement whether the client has to be renewed as well.

### 11.3 Conventions

- **Contracts:** OpenAPI generated by both frameworks (springdoc for Spring, built-in for FastAPI). *Status after Phase 1:* the backend has no springdoc dependency and generates no OpenAPI document; its contract is Sections 11.5 to 11.7 and the tests. The ai-service OpenAPI is the contract the backend client is written against; contract tests protect it.
- **Versioning:** URL prefix (`/api/v1`, `/v1`). Breaking changes require a new version.
- **Field naming:** `camelCase` in JSON on both services; times as integer milliseconds (`startMs`, `endMs`); IDs as UUID strings.
- **Errors:** both services return **RFC 9457 Problem Details** (`application/problem+json`) with a stable `code` field. *Status after Phase 1:* the backend does; the ai-service has only its health endpoints and no error handler yet, so its other errors, such as an unknown route, get FastAPI's default JSON body.
  *Phase 2, step 2.4:* the ai-service does too (`app/api/problems.py`): `title`, `status`, `detail` and `code`, without `instance`. The health answers keep their own form, and a body above 16 KiB gets the framework's own short `413` text, because it is refused before the application's code runs. The codes of the job API are `INVALID_REQUEST` (400), `JOB_NOT_FOUND` and `THUMBNAIL_NOT_AVAILABLE` (404), `NOT_FOUND` (404) for an address that does not exist, `JOB_CONFLICT` (409), `DATABASE_UNAVAILABLE` (503) and `INTERNAL_ERROR` (500).
- **Idempotency:** job submission uses the `jobId` in the body as the key (no separate header needed, since the ID is part of the resource).
- **Correlation:** the backend gives every request it handles a new random UUID, returned in the `X-Request-ID` response header and attached to what the application logs while it handles the request (Section 14.2, with its limits). An `X-Request-ID` sent by a client is ignored: the design said "generated if absent", and on 2026-12-22 it was decided never to trust a client's value. *Planned, not implemented:* forwarding the identifier to the ai-service, the dispatcher using the `jobId` as correlation ID for background calls, and the ai-service logging it.
- **HTTP client:** Spring **RestClient** (synchronous) over the JDK `HttpClient`, selected explicitly. One dedicated, pre-configured client per base URL (`AI_SERVICE_BASE_URL`, default `http://127.0.0.1:8000`); redirects are not followed, and the client asks for HTTP/1.1 only (*step 2.13a*), because Uvicorn does not speak HTTP/2 and logged a warning for each new connection. The base URL must be absolute `http(s)` with a host and without credentials, query or fragment; startup fails otherwise, without echoing the value.
- **Timeouts:** backend → ai-service calls have explicit connect/read timeouts (`AI_SERVICE_CONNECT_TIMEOUT`, default `2s`, allowed 100ms–30s; `AI_SERVICE_READ_TIMEOUT`, default `5s`, allowed 100ms–60s). The read timeout is a **deadline for the whole response** (headers and body), so a body that stalls or keeps trickling is cut off as well. The read timeout is verified over real loopback sockets; the connect timeout wiring is asserted deterministically, plus an opt-in network test (`./mvnw test -Dtests.network=true`). Both ranges are enforced at start-up: a context given a value outside its range does not start. The ai-service readiness budget must stay below the backend read timeout (Section 11.4). Later, search gets a tighter budget than job submission. Automatic retries only for idempotent requests, with backoff (none yet).
- **Response handling** (`AiServiceResponse`)**:** status first, then the content type, then the body, then body/status consistency (e.g. readiness `200` ⇔ `UP` ⇔ all checks `UP`; `503` ⇔ `DOWN`). The body is handled in two phases: it is first read into memory, **at most 64 KiB**, or 1,000,000 bytes for a thumbnail (a larger declared or actual body is rejected), and only then parsed. The client does not ask for compressed answers and never unpacks one: Spring would do it before the answer is checked, and at the read timeout it failed with an exception of its own. Failures are classified by phase, not by exception type:
  - *unavailable:* connection failures, timeouts, I/O errors while reading the body (reset, early close), unexpected `5xx`, and a `503` without a JSON body (e.g. a proxy error page);
  - *invalid response:* unexpected non-`5xx` status, another content type, a body above the limit, any parse error (syntax, encoding, shape, unknown enum value, a text in the place of a number or of true and false, a fraction in the place of a whole number, a member that is named twice), a header that cannot be read, and any inconsistency between body and status.

  **A refused body is never read to its end** (*corrected in step 2.13a*). `AiServiceHttp` closes the body itself. Spring's `JdkClientHttpResponse` reads what is left of an open body when it closes the response. So an answer that was refused for its status, its type or its declared length was still received, until its end or the read timeout: a health check of a server that never stops sending took 5 s and received more than 6 GB on the developer's Mac. Now it takes a few milliseconds. The connection is closed too, unless the whole answer had arrived already.

  Each failure is logged exactly once with a fixed description. Response bodies are untrusted: never logged and never copied into exception messages.
- **Changes from another website are refused (backend, 2026-12-27).** A browser sends a form with a file to any address without asking first, so a page the user visits could upload videos into the library (CSRF). `CrossSiteRequestFilter` refuses `POST`, `PUT`, `PATCH` and `DELETE` with `403 FORBIDDEN` when a browser sent them, which `Sec-Fetch-Site` or `Origin` shows (and, *corrected on 2026-12-30,* before an upload is received: Spring used to receive the whole body for the error page, up to 1 GB, so any website could fill the disk. The multipart resolver in `VideoUploadConfiguration` now ignores the error page, which also covers requests that Tomcat itself refuses), unless `Sec-Fetch-Site` is `same-origin`. Programs that are not browsers send neither header and are accepted. Consequences: the site and the API must share one origin, as they do through Vite's proxy, and a browser too old to send `Sec-Fetch-Site`, or a site served over plain HTTP from another computer, cannot make changes. Reading is not filtered: without CORS headers, a browser does not show the answers to another site. This is not authentication (Section 17.7).
- **The backend listens only on this computer** (*2026-12-30, part of stage A2*). It has no login, and until then every computer in the same network could watch, change and delete videos. `server.address=127.0.0.1` is the default.
  - *Opening it on purpose:* the environment variable `SERVER_ADDRESS`, for example `0.0.0.0` in a container. The backend then logs a warning at every start.
  - *An empty `SERVER_ADDRESS` is refused at the start* (`ServerAddressValidator`). Spring Boot reads it as "no address", which means every network, so a forgotten line in an environment file would have removed the protection without a word. The database may already have been migrated when this is refused.
  - *A separate port for the health checks* (`MANAGEMENT_SERVER_PORT`) is not used. It would need an address of its own (`MANAGEMENT_SERVER_ADDRESS`), otherwise it listens on every network.
  - *The other services:* Vite (development and preview) and PostgreSQL are bound to `127.0.0.1` in their configuration. The ai-service is started with Uvicorn's own default, which is `127.0.0.1` too; nothing in the project stops somebody from starting it with another `--host`.
  - *What this is not:* it is no login. Every program and every user of this computer still reaches the backend.
- **Only requests for our own host names are answered** (*2026-12-30, part of stage A2*). A website can let its own name point to `127.0.0.1` after its page was loaded (DNS rebinding). To the browser, the service then belongs to that website, so the page may read every answer, and neither CORS nor `CrossSiteRequestFilter` applies to reading. Only the `Host` header still tells the difference: the browser writes the name of the website there, and a page cannot change it. What was tried is in [PROCESS.md](PROCESS.md#dns-rebinding-what-was-tried).

  | Service | Check | Allowed by default | Setting | Refusal |
  |---|---|---|---|---|
  | backend | `AllowedHostFilter`, before the cross-site check and before any controller | `localhost`, `127.0.0.1`, `[::1]` | `BACKEND_ALLOWED_HOSTS` | `400 BAD_REQUEST` |
  | ai-service | Starlette's `TrustedHostMiddleware`, before the routes | the same | `AI_SERVICE_ALLOWED_HOSTS` | `400`, plain text |
  | Vite, development and preview | built in (`allowedHosts`), nothing is configured | `localhost`, names below it, and IP addresses | – | `403` |

  - The name has to be equal, in any letter case. The port is not compared: it says nothing about who asks. A missing, empty, malformed or second `Host` is refused.
  - A list in the setting *replaces* the default. An empty list, a wildcard, a port or a URL in it stops the start.
  - `X-Forwarded-Host` and `Forwarded` are not looked at, because anybody can send them. Behind a proxy, the name that the proxy sends in `Host` has to be in the list.
  - *In a container* the list needs the name under which the service is reached, for example `AI_SERVICE_ALLOWED_HOSTS=ai-service`, and `127.0.0.1` if a health check asks from inside.
  - The name is not logged, because it comes from outside.
  - *The backend is no second line behind Vite:* Vite's proxy writes the backend's own address into `Host`. What Vite accepts is therefore accepted, so its `allowedHosts` must never be opened.
  - *Not covered:* a separate port for the health checks (not used, see above) has neither this check nor the cross-site check. With HTTP/2 from the start (off by default) legitimate requests would be refused too, because they carry no `Host`. That a second `Host` is refused by the ai-service is the work of Uvicorn's parser `h11`; another parser would have to be tried first.
  - *Limits:* **this is no login either.** It stops websites in a browser. A program can send any `Host`. It also does not limit how often somebody asks.
- **Security (minimal, for now):** ai-service is reachable only on the internal Docker network; a shared internal token header is added when anything runs outside localhost.

### 11.4 Readiness timeout budget (ai-service → PostgreSQL)

`GET /health/ready` must answer before the backend gives up (`AI_SERVICE_READ_TIMEOUT`, 5 s). It must not pile up threads or connections when the database hangs.

| Layer | Setting | Default | Enforced by |
|-------|---------|---------|-------------|
| backend → ai-service | connect / whole-response read timeout | 2 s / 5 s | JDK `HttpClient` (Section 11.3) |
| ai-service readiness | total deadline (`DB_READINESS_TIMEOUT_SECONDS`) | 3 s | measured from the start of the probe |
| connect | `DB_CONNECT_TIMEOUT_SECONDS` (minimum 2: psycopg would raise 1 to 2, and read 0 or less as no timeout and wait up to 130 s) | 2 s | psycopg, **per resolved address** |
| query | remaining budget after connect | ≤ 3 s − connect time | `ConnectionDeadline`: a timer that shuts down the connection's socket |
| query (server side) | `statement_timeout` (`DB_READINESS_STATEMENT_TIMEOUT_MS`) | 1 s | PostgreSQL (only while the server is reachable) |
| concurrency | `DB_READINESS_MAX_CONCURRENCY` | 2 | non-blocking semaphore: a third concurrent probe fails immediately (`503`) |

Settings validation rejects a connect or statement timeout that is not shorter than the readiness deadline.

**How a probe works.** Each probe opens a fresh, direct psycopg connection: no pool, and no SQLAlchemy, whose first-connect dialect queries would run outside the deadline. The connection uses `autocommit` and the readiness `statement_timeout`. The probe runs `SELECT 1` and always closes the connection. If the remaining budget runs out during the query (for example, a half-open connection after a network partition), the timer calls `shutdown()` on a duplicate of the socket descriptor. The blocked driver call then returns at once with an error. A lock, a "finished" flag and joining the timer before `close()` guarantee that the timer never touches a descriptor number the OS has reused. Failures are logged with the error class and SQLSTATE only; driver messages are never logged, since they may contain connection details. psycopg gives a failed connection attempt no SQLSTATE, so a refused connection and a rejected password are both logged as `OperationalError (sqlstate=None)`: the log does not tell them apart.

**Verified** with integration tests against an isolated Testcontainers database, with a TCP proxy that stops forwarding after the first query message:
- the probe returns at the deadline (2.5 s in tests);
- the timer thread is gone afterwards;
- the client socket is closed;
- with two stalled probes, a third is rejected in under 100 ms and no third connection is opened.

Two more properties are verified without the proxy. A probe gives its concurrency slot back: against the isolated database, readiness answers `200` more times in a row than the limit, and in a unit test more failing probes in a row than the limit each fail as a probe, none at the limit. The deadline is measured from the start of the probe: in a unit test with a stand-in connection, after a connect that takes 1.5 s of a 2 s deadline the query is cut off at about 2 s, not 3.5 s.

An end-to-end run (backend jar + ai-service + isolated database + proxy) showed `/actuator/health/ai-service` `DOWN` after about 3.0 s, classified as *not ready* (not as a transport failure). Liveness was unaffected.

**Rejected alternatives.**
- *Server-side `statement_timeout` alone:* useless when the server or network is gone.
- *TCP keepalives:* minutes, not seconds, and OS-dependent.
- *Coroutine timeout around a sync call:* the worker thread stays blocked in the driver.
- *psycopg `AsyncConnection` with a task timeout:* the connect phase was bounded, but on cancellation during a query psycopg first sends a cancel request and waits for it. In the half-open experiment, a 1 s deadline returned only after about 11 s.

**Limits — no absolute deadline is claimed:**
- **Connect** is bounded by `DB_CONNECT_TIMEOUT_SECONDS` per resolved address. A host name that resolves to N unreachable addresses can take up to N × 2 s. The local default is therefore `127.0.0.1`, not `localhost`.
- **DNS resolution** is bounded only by the operating system's resolver.
- **Server side:** limiting probes in Python does not limit PostgreSQL. After a partition, the server keeps the backends of aborted connections until its own TCP stack notices, which was observed in experiments. If this becomes a problem, the remedy is server configuration (e.g. `tcp_keepalives_idle`/`interval`/`count`, `tcp_user_timeout`, `client_connection_check_interval`, `idle_session_timeout`). This is not configured yet and needs approval.
- Pooled application connections (future repositories) are outside this budget. They get their own timeouts when introduced. *Phase 2, step 2.3:* PostgreSQL stops their queries after `DB_STATEMENT_TIMEOUT_MS`. This works only while the server is reachable: a query on a connection that the network cut off without notice is still not bounded on the client's side.

### 11.5 Upload endpoint (backend)

`POST /api/v1/videos` (`VideoUploadController`, `video/api`) is a thin adapter over `UploadVideoService` (Section 10.4). It adds no upload rules of its own.

**Request.** `multipart/form-data` with exactly one text field `title`, exactly one file part `file`, at most one text field `folderId` (Section 11.8), and nothing else. The request shape is checked against the parts the server actually received (`HttpServletRequest.getParts()`), not against the parameter maps: those merge repeated values and query parameters, and hide which value came from a file part. Rejected with `400`:
- a missing `title` or `file` → `MISSING_FIELD`;
- a second `title`, `file` or `folderId` → `DUPLICATE_FIELD`;
- any other part, `title` sent as a file, `file` sent without a filename, **any query parameter** or a path parameter (`/api/v1/videos;name=value`, which Spring would otherwise ignore) → `UNEXPECTED_FIELD`.

Tomcat silently drops parts without a name (or without `Content-Disposition`), so the endpoint never sees them. A body whose boundary does not match the header parses as zero parts and is answered with `MISSING_FIELD`.

**Response.** The endpoint produces `application/json`; a client whose `Accept` header excludes it (for example only `application/problem+json`, or `text/html`) gets `406 NOT_ACCEPTABLE` before the request is examined. Error responses are `application/problem+json` whatever the client accepts. `201 Created`, `Location: /api/v1/videos/{videoId}`, body `{videoId, jobId, status, folderId}` with `status = UPLOADED`. The response is sent only after the commit (Section 10.4). The `Location` URL is the details endpoint of Section 11.6.

**The upload stream.** The controller opens the part's stream and always closes it. If opening fails, the service is not called (`500 UPLOAD_FAILED`). After a failed upload, a close failure is added to the original exception as suppressed. After a successful upload, a close failure is logged as a warning (video ID and exception class) and the response stays `201`. Nothing is deleted: the video is committed.

**Errors.** Every error handled in Spring MVC is an RFC 9457 problem (`application/problem+json`) with a stable `code`, a fixed `detail` text and `instance` set to the matched route template (`about:blank` when no controller route matched). Spring would otherwise fill `instance` with the raw request path. No response contains an exception message, an input value, the request path, a class name, SQL or a file path. Protocol headers that Spring adds stay (`Allow` on `405`).

Two handlers:
- `VideoUploadExceptionHandler` (`video/api`, scoped to the upload controller, highest precedence) maps the upload's own failures.
- `GlobalExceptionHandler` (`shared/api`, lowest precedence) extends Spring's `ResponseEntityExceptionHandler` for the framework errors (`404`, `405`, `415`, `413`, …) and handles multipart failures plus a final catch-all. It has to be global: Spring parses the multipart body **before** it chooses a handler, so a parse failure has no controller and a scoped advice would never see it.
- `ProblemErrorController` (`shared/api`) replaces Spring Boot's container error page (`/error`), whose JSON body includes the request path. It answers with the recorded status's problem and `instance: about:blank`; a direct request to `/error` is a `404`.

| Cause | Status | `code` |
|-------|--------|--------|
| Missing / duplicate / unexpected part, query parameter | `400` | `MISSING_FIELD` / `DUPLICATE_FIELD` / `UNEXPECTED_FIELD` |
| Invalid title | `400` | `INVALID_TITLE` |
| Empty file | `400` | `EMPTY_FILE` |
| Declared type does not match the content | `400` | `CONTENT_TYPE_MISMATCH` |
| Declared type not `video/mp4` or `video/webm` | `415` | `UNSUPPORTED_CONTENT_TYPE` |
| Content is not a recognized MP4/WebM | `415` | `UNRECOGNIZED_CONTENT` |
| Request body is not multipart | `415` | `UNSUPPORTED_MEDIA_TYPE` |
| Malformed multipart (no or empty boundary parameter, body ends before the closing boundary) | `400` | `MALFORMED_MULTIPART` |
| Body Tomcat could not read (client disconnected; for other requests also an invalid chunked encoding) | `400` | `BAD_REQUEST` (container error page, see below) |
| Over a size or part limit (file, request, form field, part count, part header) | `413` | `UPLOAD_TOO_LARGE` |
| Too many uploads at once / not enough disk space / no `Content-Length` / too slow (Section 10.6) | `503` / `507` / `411` / `408` | `TOO_MANY_UPLOADS` / `NOT_ENOUGH_DISK_SPACE` / `LENGTH_REQUIRED` / `REQUEST_TOO_SLOW` |
| Unknown path / wrong method | `404` / `405` | `NOT_FOUND` / `METHOD_NOT_ALLOWED` |
| Uploaded file cannot be opened; multipart failure not proven to be the client's | `500` | `UPLOAD_FAILED` |
| Storage failure | `500` | `STORAGE_FAILED` |
| Database unreachable (classified as in Section 11.6) | `503` | `DATABASE_UNAVAILABLE` |
| Other database or transaction failure | `500` | `DATABASE_FAILED` |
| Commit outcome unknown (the response includes `videoId`; the video may exist) | `500` | `UPLOAD_OUTCOME_UNKNOWN` |
| Anything else | `500` | `INTERNAL_ERROR` |

**Multipart failures.** A `MultipartException` is a client error only on reliable evidence: the multipart `Content-Type` has no usable `boundary` parameter (missing, or empty after removing quotes, as Tomcat reads it), or the cause chain (at most 8 levels) contains Tomcat's `MalformedStreamException` or `BadRequestException` (the body could not be read as sent; `ClientAbortException` is a subclass). Exception messages are never parsed. Everything else, for example an unwritable temporary directory or a full disk, is `500 UPLOAD_FAILED`. Size and count limits arrive as `MaxUploadSizeExceededException` → `413`. These classes are Tomcat's internal (repackaged) ones, so a Tomcat upgrade can move them; the HTTP tests would then fail.

**Limits.** With `VIDEO_MAX_UPLOAD_SIZE` = *M* (`VideoUploadConfiguration`):
- file part ≤ *M*;
- whole request ≤ *M* + 1 MiB;
- Tomcat applies its file size limit to **text fields too**, and `server.tomcat.max-http-form-post-size` (default 2 MB) to the text fields together;
- more than 50 parts, or a part header over 512 bytes → `413` (Tomcat defaults).

The service checks the size again while storing (Section 10.4).

**Logging.** A `5xx` is logged once at `ERROR` with the `code`, the route template, the exception class names of the cause chain (at most 5) and, for a database error, its SQLSTATE (Section 11.6, which also covers what Hibernate and the connection pool log). It never includes messages, a stack trace, the raw path, the query string or headers. A client error is logged only by the two feature handlers, at `DEBUG` and with the `code` only; the shared handlers (`GlobalExceptionHandler`, `ProblemErrorController`) log nothing for one. Spring's own warning for a `405` (logger `PageNotFound`, which quotes the request's method) is not written: `GlobalExceptionHandler` overrides the method that writes it.

**What Spring MVC does not handle.** Not every malformed request gets the endpoint's own problem response:
- *A body Tomcat cannot read* (the client disconnects mid-upload): Tomcat records an error on the request, and Spring 7.0 then only logs its own multipart failure and still calls the controller (`DispatcherServlet.checkMultipart`). Reading the parts fails there, and the controller passes the failure on as a `MultipartException`, so it is classified as the client's (no `ERROR` log). Tomcat then still forwards to the container error page, so the client gets `400` with `code: BAD_REQUEST` from `ProblemErrorController`, not `MALFORMED_MULTIPART`. A disconnected client receives nothing.
- *A refused body:* a request whose stated size is over the limit is answered before its body is read. In every refusal the rest of the body is not read, and the connection is closed (Section 10.6).
- *Protocol-level errors* (invalid request line, an undecodable path such as `/%zz`, oversized headers) are answered by Tomcat before Spring runs, with Tomcat's own HTML error page, not a problem detail. In the second review's probes (`/%zz…`, a garbage request line, a 20 KB header, an unsupported `Expect`) the page contained only the status line, no request values; this is not covered by a test.
- *A failure after the response was committed* cannot change the status already sent.

**Not ready for public exposure.** There is no authentication, authorization or rate limiting yet. An upload temporarily needs up to twice its size on disk: Tomcat's temporary part file plus the stored copy. The API must stay on a trusted network (local development) until these are added. By default only this computer reaches it (Section 11.3). The number of uploads at once, their speed and the disk space they may take are limited (Section 10.6), but not for each user.

### 11.6 Catalog endpoints (backend)

`GET /api/v1/videos` and `GET /api/v1/videos/{id}` (`VideoCatalogController`, `video/api`) are thin adapters over `VideoCatalogService` (`video/application`, plain Java). Both are read-only.

**List.** `GET /api/v1/videos?page=0&size=20` → `200`:

```json
{
  "items": [
    {"videoId": "…", "title": "…", "status": "UPLOADED", "contentType": "video/mp4",
     "sizeBytes": 1048576, "durationMs": null, "createdAt": "2026-12-22T10:15:30.123456Z"}
  ],
  "page": 0, "size": 20, "totalItems": 1, "totalPages": 1
}
```

- Order: newest first (`created_at DESC`), then `id` ascending as PostgreSQL orders UUIDs, so the order is total and stable.
- `durationMs` is always present; it is `null` until the indexing pipeline measures it (Phase 2). `createdAt` is ISO-8601 in UTC.
- An empty catalog, or a page past the end, is `200` with an empty `items`, not an error.

**Details.** `GET /api/v1/videos/{id}` → `200` with the same seven fields plus:

```json
{"playbackUrl": "/api/v1/videos/<id>/content", "latestJob": {"jobId": "…", "status": "PENDING"}}
```

- `latestJob` is the video's newest ingestion job (the one that was added last, by `accepted_order`), or `null` when it has none. Only its id and status are returned: never `last_error`, the attempt count or the claim fields.
- `playbackUrl` is a **relative** URL built from the route constant and the id (`VideoRoutes`). It is never built from the `Host` header or a forwarding header, so a client cannot make the server hand out a URL that points elsewhere. It is the address of the content endpoint (Section 11.7).
- No response contains the storage key, a file path or any other internal value.

**Pagination and its limits.**

| Rule | Value |
|------|-------|
| `page` | `0` or more; default `0` |
| `size` | `1` to `100`; default `20` |
| Offset (`page × size`) | at most `10,000` |

- `totalItems` and `totalPages` describe the **whole catalog**, not what can be requested. With more than about 10,000 videos, `totalPages` reports pages that the offset limit refuses: with `size=20`, pages `0` to `500` can be requested and page `501` is `400 INVALID_PAGINATION`, whatever `totalPages` says. A client must treat the offset limit, not `totalPages`, as the end of what it can page through. The videos beyond it stay reachable by id.
- **A page is consistent; a sequence of pages is not.** Each request reads its page and its total from one database snapshot (below). Two requests are two snapshots: when videos are uploaded (or, later, deleted) between them, offset pagination can show a video on two pages or skip one. This is a property of offset pagination, accepted for the MVP.
- **The limits cap the response, not the database's work.** The page size bounds the rows returned and the offset limit bounds the rows skipped, and each request sends a fixed number of statements. But `COUNT(*)` reads every row of `core.videos` (PostgreSQL has no stored row count), and without an index on `(created_at DESC, id)` the ordered query sorts the table. Both grow with the catalog. Deferred until the catalog size calls for them, each needing its own approval: that index (a migration; none was added in this step), and cursor (keyset) pagination, which would replace the offset and the exact total and so change the API.

**Strict input.** Whatever is not exactly the expected form is rejected with `400`, never corrected or ignored (`VideoCatalogParameters`):
- The list accepts only `page` and `size`, each at most once, as 1 to 9 ASCII digits (leading zeros allowed). They are read from the **raw** query string, not from the container's decoded parameter map, which keeps the first of several values and silently drops what it cannot decode. For a parameter whose name is literally `page` or `size`, a percent-encoded value (`page=%31`), a sign, a space, an empty value, a second occurrence or a value outside the limits is `INVALID_PAGINATION`. Any other name is `UNEXPECTED_PARAMETER`: this includes a percent-encoded spelling of a known name (`%70age=1`) and an empty name (`?&`, `?page=1&`). A bare `?` is accepted as no parameters.
- The details endpoint accepts no query string at all, not even an empty one (`UNEXPECTED_PARAMETER`).
- Path parameters (`/api/v1/videos;x=1`) are `UNEXPECTED_PARAMETER` on both.
- The id must be a UUID in the canonical 8-4-4-4-12 form, in either letter case (`INVALID_VIDEO_ID`); Java's `UUID.fromString` alone would also accept shorter groups such as `1-1-1-1-1`. Percent-encoding in the path is left to the container and to Spring, with no URL parsing of our own: the id is validated **after** their single decoding, so `%61…` or `…%2D…` that decodes to a canonical UUID is that id. What does not decode to exactly the id is refused (all tested over a raw socket): a double encoding (`%2561…`, still containing `%` after one decoding), an encoded separator kept as part of the value (`%3B`, `%3F`, `%26`, `%23`), an encoded slash or backslash, and malformed or dangerous encodings (`%`, `%zz`, `%00`, an overlong `%C0%AF`, an encoded line break) are all `400`; a real path parameter on the id is `400 UNEXPECTED_PARAMETER`, and one in another segment (`/api/v1/videos/;x=1/<id>`) matches no route (`404`). Some of these are answered by Tomcat's own error page, not a problem detail (Section 11.5).
- An invalid id is `400` and a well-formed id that does not exist is `404 VIDEO_NOT_FOUND`: the two are never confused.

**One read-only snapshot per request.** Each service call runs both of its queries in one new transaction that is read-only and `REPEATABLE READ`, so the page and its total (or the video and its latest job) come from the same snapshot; under the default `READ COMMITTED` each statement would see its own. The tests check on PostgreSQL itself that both settings arrive (`transaction_isolation`, `transaction_read_only`, and a write refused with SQLSTATE `25006`).
- The transaction contains only the two queries. The response is built, and a missing video is reported, after it ended. The service refuses to run inside a caller's transaction, which would decide the isolation level in its place.
- Cost: a snapshot is not free. Like every PostgreSQL transaction it holds a pooled connection, takes ordinary shared (`ACCESS SHARE`) locks on the tables it reads until it ends, and for as long as it is open it prevents `VACUUM` from removing row versions newer than its snapshot. This is why it is kept to two short queries. A read-only `REPEATABLE READ` transaction that only runs `SELECT`s does not block writers and does not fail with serialization errors (PostgreSQL documentation, "Transaction Isolation" and "Explicit Locking"; not measured here).
- The transaction is managed explicitly (`PlatformTransactionManager`) and not through `TransactionTemplate`: when a query fails and the rollback then fails too (the connection is gone), the query's failure is the one reported and the rollback's is attached to it as suppressed. With the template the rollback failure replaced it, and a lost connection was reported as an unclassifiable error.
- After a success, a missing video or a failure, the connection returns to the pool with its default settings (tested: no active connection, `read committed`, writable).

**Queries per request** (prepared statements counted by Hibernate statistics): list 2 (page, count), whatever the page holds; details 2 (video, latest job); a missing video 1, since no job is looked up for it. There is no per-item query. The count does not include the transaction control the driver sends around them (begin, commit, and setting and restoring the isolation level); those round trips were not measured.

**Errors.** The problem format, the logging rules and the framework errors are those of Section 11.5. `VideoCatalogExceptionHandler` is scoped to the catalog controller and the content controller (Section 11.7).

| Cause | Status | `code` |
|-------|--------|--------|
| `page`/`size` malformed, repeated or outside the limits; offset over 10,000 | `400` | `INVALID_PAGINATION` |
| Any other query parameter, a query string on the details endpoint, a path parameter | `400` | `UNEXPECTED_PARAMETER` |
| Id not a canonical UUID | `400` | `INVALID_VIDEO_ID` |
| No video with this id | `404` | `VIDEO_NOT_FOUND` |
| Other method / `Accept` excludes `application/json` / trailing slash or deeper path | `405` / `406` / `404` | `METHOD_NOT_ALLOWED` / `NOT_ACCEPTABLE` / `NOT_FOUND` |
| Database cannot be reached | `503` | `DATABASE_UNAVAILABLE` |
| Any other database, transaction or persistence failure, including a stored row that breaks a domain rule | `500` | `DATABASE_FAILED` |
| Anything else | `500` | `INTERNAL_ERROR` |

`instance` is the route template for the list (`/api/v1/videos`). For the details endpoint it is `about:blank`: the template `/api/v1/videos/{id}` is not a valid URI, and the raw path would echo the client's input. The server log still names the template.

**Unavailable or failed** (`DatabaseFailures`, `shared/api`). The decision reads exception types and SQLSTATEs along the cause chain (at most 10 levels), never a message. Unavailable (`503`, the client may retry later):
- Spring's `DataAccessResourceFailureException`;
- a JDBC connection exception: `SQLTransientConnectionException` (the pool gave no connection in time) or `SQLNonTransientConnectionException`;
- SQLSTATE class `08` (connection exception), `57P…` (the server is shutting down or starting) or `53300` (too many connections). This covers a connection lost while a transaction was started, or during a query, a commit or a rollback.

A transaction that could not be started is **not** unavailability by itself. Spring wraps every failure to begin one in `CannotCreateTransactionException`, also a configuration or programming error, so the wrapper is ignored and only its causes decide: with one of the causes above it is `503`, otherwise `500 DATABASE_FAILED`. With the database stopped, the real chains were `CannotCreateTransactionException ← PSQLException` with SQLSTATE `57P01` or `08006` (test log).

Everything else is `500`: a rejected statement, a mapping error, corrupted data. A stored row that breaks a domain rule surfaces as a `DataAccessException` because the repository's exception translation wraps the mapper's error, so its code is `DATABASE_FAILED`, not `INTERNAL_ERROR`. Tested against a real database: no free connection, a connection terminated between the two queries, and a stopped database are `503`; a corrupted row is `500`. Not tested against a real database: a failure exactly during the commit of a read (covered with a failing transaction manager in a unit test only), and a failure while the connection is returned to the pool after the commit.

The upload endpoint uses the same classification (`VideoUploadExceptionHandler` calls `DatabaseFailures` too), so one database failure gets one status on both endpoints of the route. This changed two upload answers in step 1.8: a connection lost in the middle of a statement is now `503` (was `500`), and a transaction that cannot start for a reason other than connectivity is now `500` (was `503`).

**What the server log contains.** For a `5xx`, the handlers log one `ERROR` line (`ServerErrorLog`): the `code`, the route template, the exception class names of the cause chain and, for a database error, its **SQLSTATE** (only when it has the standard five-character form), for example `code=DATABASE_UNAVAILABLE, route=/api/v1/videos, exceptions=…CannotCreateTransactionException <- org.postgresql.util.PSQLException, sqlState=57P01`. Never a message.

- **Hibernate's own error log is switched off.** Hibernate 7.4 (`SqlExceptionHelper.logExceptions`) logs every `SQLException` it converts at `WARN` on the logger `org.hibernate.orm.jdbc.error`: one line with the error code and SQLSTATE (`HHH000247`) and one with the exception's **message**. PostgreSQL's messages quote data: a check violation prints the whole row (`Failing row contains (…)`, including title and storage key) and a unique violation prints the key. The setting `hibernate.jdbc.log.errors=false` (`spring.jpa.properties.…` in `application.properties`) turns off exactly this logging and nothing else: Hibernate's other loggers, its SQL warning log (`hibernate.jdbc.log.warnings`) and the exceptions themselves are unchanged. The SQLSTATE that the removed line carried is now in the handler's line. Found by reading the 7.4.18 class file and confirmed in the test output (the lines were there before the setting and are gone after it).
- **The driver's messages leave out the details of the server** (*step 2.13b*, `logServerErrorDetail=false`). When PostgreSQL refuses a row, the details of its error quote it: a title, or the beginning of a picture. The driver put them into the message of its exception, so any code that logs such a message would have printed them. The SQLSTATE and the constraint's name stay.
- **What is lost:** a database error outside an API request (none exists yet; the future dispatcher will be the first) is no longer logged by Hibernate, so that code must log its own failures the same way.
- **Still logged by the connection pool:** when a connection breaks, HikariCP logs `marked as broken because of SQLSTATE(…)` at `WARN` with the driver's exception and stack trace, for example `FATAL: terminating connection due to administrator command`. It does this only for the errors it treats as a broken connection (HikariCP 7.0.2 `ProxyConnection`, read from the class file: SQLSTATE class `08`, `0A000`, `57P01` to `57P03`, `01002`, two Sybase states and three vendor error codes), not for constraint violations, whose messages are the ones that quote row data. It is left on as the pool's own diagnosis.

**Not ready for public exposure.** As for the upload: no authentication, authorization or rate limiting. Anyone who can reach the API can list every video and trigger the `COUNT` and the sort above as often as they like. The API must stay on a trusted network until these are added (Section 17.7).

### 11.7 Content endpoint (backend)

`GET` and `HEAD /api/v1/videos/{id}/content` (`VideoContentController`, `video/api`) return the stored file of a video, whole or one byte range of it. This is the address in `playbackUrl` (Section 11.6) and what a browser's `<video>` element requests. Any video that has a record can be played, whatever its status.

**Who does what.** `VideoContentService` (`video/application`) finds the video and checks its file; `RequestedRange` reads the `Range` header and decides what to send; Spring's resource converter copies the bytes to the response through a small buffer. No byte of a video is held in memory beyond that buffer.

**Responses.**

| Request | Status | Headers besides `Content-Type`, `Accept-Ranges: bytes`, `X-Content-Type-Options: nosniff` | Body |
|---------|--------|------|------|
| `GET`, no usable range | `200` | `Content-Length: <size>` | the whole file |
| `GET`, one satisfiable byte range | `206` | `Content-Range: bytes <first>-<last>/<size>`, `Content-Length: <last-first+1>` | exactly those bytes |
| `HEAD`, with or without `Range` | `200` | `Content-Length: <size>` | none; the file is not opened |
| `GET`, range that selects no byte | `416` | `Content-Range: bytes */<size>`; problem detail, no media headers | `RANGE_NOT_SATISFIABLE` |
| `GET`, malformed `Range` | `400` | problem detail | `INVALID_RANGE` |

- `Content-Type` is the type recorded at upload (`video/mp4` or `video/webm`); the file's bytes are never inspected to guess it. `nosniff` tells the browser not to guess either.
- A range that reaches past the end is cut at the end: `bytes=250000-999999999` of a 300,000-byte file is `bytes 250000-299999/300000`.

**How the `Range` header is read** (RFC 9110, section 14; `RequestedRange`). *Background:* a range request names a unit and a list of ranges, `bytes=0-99` (first to last, both included), `bytes=100-` (from 100 to the end) or `bytes=-500` (the last 500 bytes).

| Header | Answer | Why |
|--------|--------|-----|
| No `Range` | `200`, whole file | |
| A unit other than `bytes`, for example `items=0-5` | `200`, whole file | HTTP requires an unknown range unit to be ignored. Unit names are compared without regard to case, so `BYTES=0-9` is a byte range |
| `Range` together with `If-Range` | `200`, whole file | `If-Range` means "send the range only if the file is still the version I have". This server issues no validator (`ETag`, `Last-Modified`), so the condition can never be confirmed, and HTTP then requires the range to be ignored. The `Range` header is not even read |
| One byte range | `206`, or `416` when it selects no byte: a first position at or after the end, or a suffix of length 0 (`bytes=-0`) | |
| Several byte ranges, at least one satisfiable | `200`, whole file | Allowed by HTTP (a server may ignore `Range`); avoids `multipart/byteranges` bodies, which browsers do not need for playback (Section 8.1) |
| Several byte ranges, none satisfiable | `416` | |
| `bytes=` followed by anything else: letters, signs, a space inside a range, a last position before the first (`bytes=5-2`), or nothing at all (`bytes=`, `bytes=,`) | `400` | |
| A list of more than 16 elements, a header longer than 512 characters, or more than one `Range` header | `400` | Keeps parsing bounded |

- **Every range is validated before any decision.** `bytes=0-9,abc` is `400`, not "several ranges, so the whole file", and `bytes=1000000-,abc` is `400`, not `416`.
- **Empty list elements are skipped**, as HTTP requires of a recipient (RFC 9110, section 5.6.1.2): `bytes=0-99,` is one range and `bytes=0-9,,20-29` is two. They still count towards the limit of 16.
- **Malformed and unsatisfiable are different errors.** `400` depends only on the header's text; `416` depends on the file's size and tells it.
- **`Range` is looked at last.** HTTP evaluates it only when the answer without it would be `200` (RFC 9110, section 14.2). So the id and the query string are validated and the video and its file are found first: an unknown id with a malformed `Range` is `404`, not `400`.
- **Numbers of any length.** Positions are compared exactly, whatever their length (the header's length is limited, so they are at most a few hundred digits). One too large for a 64-bit number then counts as "past the end": `bytes=5-99999999999999999999` is cut at the end, `bytes=99999999999999999999-` is `416`, and `bytes=99999999999999999999-5` is `400`. Nothing overflows. Only ASCII digits are digits.
- **`HEAD` ignores `Range` entirely**, including a malformed one: HTTP defines range handling for `GET` only.
- **Not implemented: `ETag`, `Last-Modified`, conditional requests and caching headers.** A player that resumes a download after the file changed cannot detect the change. Files are never modified after upload today; these headers become necessary once videos can be replaced or deleted.

**Why not Spring MVC's own Range support.** Returning a file `Resource` with status `200` makes Spring MVC process the `Range` header by itself (`AbstractMessageConverterMethodProcessor`, Spring Framework 7.0.12; read in the class file and probed with a test). Correct for single ranges, but in the probe: an unsatisfiable or malformed range was answered `416` **with the entire file as the body**; several ranges produced a `multipart/byteranges` body; `If-Range` was not evaluated; and malformed and unsatisfiable were the same `416`. Spring applies this to every resource except an `InputStreamResource`. So:

- every body is an `InputStreamResource`. Spring copies it and does not look at `Range` again, which matters when this endpoint decided to ignore the header (several ranges, an unknown unit, `If-Range`): tested over real HTTP that those answers are `200`, complete, without `Content-Range` and not multipart;
- the length and `Content-Range` are set by the controller, and the stream behind the resource (`StoredBytes`) yields exactly the promised bytes: it skips to the first position by seeking, stops after the last, and fails if the file ends early;
- Spring's `ResourceRegion` type, the documented way to return one range, was tried first and dropped: its converter refuses a handler whose declared return type is not `ResourceRegion` itself, and one handler has to return either a whole file or a range.

**The file is checked before the response starts** (`VideoContentService.locate`).

1. The video is read from the database by id. No record → `404 VIDEO_NOT_FOUND`.
2. The file is looked up through `VideoFileStorage.open` with the stored key (Section 10.2): the path is resolved inside the storage root, and it must be a regular file, not a directory and not a symbolic link (checked without following links). Nothing is read yet. The key comes from the database, never from the request.
3. The file's size must equal `size_bytes`.

A record whose file is missing, unreadable, not a regular file or of another size is `500 VIDEO_CONTENT_UNAVAILABLE`. It is not `404`: the video exists, and the fault is the server's. Nothing of a file that fails these checks is sent.

**Remaining gap (time of check, time of use).** The checks and the transfer are separate steps, and the file can change between them or during the transfer. What happens then:
- deleted, or made unreadable, before the transfer opens it → `500 VIDEO_CONTENT_UNAVAILABLE` (Spring would otherwise answer `200` with an empty body: its converter swallows "file not found");
- shorter than promised → the response is cut and the connection closed, and the failure is logged as a server error;
- longer → only the promised number of bytes is sent;
- replaced by a symbolic link after the check → the link is followed: the "not a link" check is made once, before the transfer, and the later size reading and opening follow links;
- **replaced by a different file of the same size → the new content is sent, undetected.** Likewise a file replaced between two range requests gives a client parts of two files. Detecting this needs a content hash or a version per file (and `ETag`/`If-Range` to tell the client), which do not exist. Nothing in the application replaces a stored file; all of these require write access to the storage directory.

**No database connection is held during the transfer.** The lookup is one query in a short read-only transaction of its own (`SnapshotRead`, the explicit transaction handling that the catalog uses, Section 11.6, now shared by both services), finished before `locate` returns; the service refuses to run inside a caller's transaction, which would stay open until the last byte. `spring.jpa.open-in-view` is `false`, so the web layer holds no connection either. Tested: with the pool reduced to one connection and a client that stopped reading a 256 MB response, the pool reports no active connection and other requests are served.

**Failures while sending** (`VideoCatalogExceptionHandler`). The headers and the first bytes may already be on the wire, so the answer depends on two questions:

| | Response not started | Response started |
|---|---|---|
| **The client went away** (closed the tab, sought elsewhere) | nothing to answer | nothing is written; logged at `DEBUG` only. This is normal for video |
| **Reading the file failed** | the media headers are discarded and a `500 VIDEO_CONTENT_UNAVAILABLE` problem is sent | nothing is written: JSON appended to video bytes would corrupt the stream. The body ends early, **the connection is closed**, and one `ERROR` line is logged |

- **Telling the two apart.** Both arrive as an `IOException` from the same copy loop. Every failure to read the file is turned into a `StoredFileReadException` where it happens (`StoredBytes`), and the handler decides by that type: it is logged as `ERROR` with `code=VIDEO_CONTENT_UNAVAILABLE`. Only what remains, a failure to write, is checked with Spring's `DisconnectedClientHelper` (Tomcat's `ClientAbortException`, "broken pipe", "connection reset").
- Why not that helper alone: it also takes every `EOFException`, and any exception whose message mentions a broken pipe, for a disconnect, and Spring's converter swallows `FileNotFoundException`. Without the dedicated type a shortened file was logged as a disconnect and a deleted one answered `200` with an empty body; found by tests that failed before this was done.
- **Closing the connection** (`AbortedResponseFilter`, `shared/api`). A handler that just ends the request leaves an HTTP/1.1 keep-alive connection open with fewer bytes than `Content-Length` promised: the client waits for the rest, and the next response on that connection would be read as video bytes (found in review, reproduced with a test). The handler therefore marks the request, and a filter ends it with Tomcat's `CloseNowException`, on which Tomcat closes the connection. Tomcat logs that exception at debug level only; any other exception would add an `ERROR` with a stack trace. Tomcat then still includes the error page, so `ProblemErrorController` writes nothing into a response that has started. The last-resort handler (`GlobalExceptionHandler`) does the same for any unexpected exception after the response started.
- A client that receives a cut response sees fewer bytes than `Content-Length` and a closed connection, which HTTP clients report as an incomplete response.

**A lost connection during the lookup is `503`, not `404` or `500`.** Found on Linux, where a stopped database was answered `500` on this route. Two things hid the real failure, and both were fixed:
- Hibernate's `EntityManager.find` does not throw when its statement fails inside a transaction: it logs the error (with the driver's message and the SQL) and returns `null` (Hibernate 7.4 `SessionImpl.find`, its handling of HHH-12472; seen in the test log as `HHH90010102`). The repository reported that as "no such video". `JpaVideoRepository.findById` is now a query, which throws. This also affected `GET /api/v1/videos/{id}` since step 1.3.
- The rollback on the dead connection then failed with the pool's `Connection is closed`, which has no SQLSTATE, and with Spring's declarative transaction that failure replaces the query's. `SnapshotRead` keeps the query's failure and attaches the rollback's as suppressed.

**Errors.** Format and logging as in Section 11.5; the handler is shared with the catalog.

| Cause | Status | `code` |
|-------|--------|--------|
| Malformed `Range` (see above) | `400` | `INVALID_RANGE` |
| Id not a canonical UUID | `400` | `INVALID_VIDEO_ID` |
| A query string or a path parameter | `400` | `UNEXPECTED_PARAMETER` |
| No video with this id | `404` | `VIDEO_NOT_FOUND` |
| Other method (`Allow: GET, HEAD`) | `405` | `METHOD_NOT_ALLOWED` |
| No byte selected | `416` | `RANGE_NOT_SATISFIABLE` |
| File missing, not a regular file, of another size, or failing to be opened or read before the response started | `500` | `VIDEO_CONTENT_UNAVAILABLE` |
| Database | `503` / `500` | `DATABASE_UNAVAILABLE` / `DATABASE_FAILED` (Section 11.6) |

Problem responses are a few hundred bytes of JSON, never video bytes, and carry none of the media headers. The log line for `VIDEO_CONTENT_UNAVAILABLE` names exception classes only: no path, no storage key.

**Limits and what is not protected.**
- **One request thread per transfer.** The copy is blocking, so a transfer occupies a Tomcat thread until it ends, and a client that reads slowly holds it for as long as it likes. Enough such clients exhaust the thread pool. No per-client limit, timeout policy or asynchronous sending was added; whether Tomcat's own write timeout ends a transfer to a client that stopped reading entirely was not measured.
- **No authentication, authorization or rate limiting**, as for the other endpoints: anyone who can reach the API can download any video whose id they know or list (Section 17.7).
- No `ETag`, `Last-Modified`, `Cache-Control` or `Content-Disposition`; no `multipart/byteranges`.
- **`Accept` is not negotiated.** The media type is the one recorded at upload: a request whose `Accept` header does not list it still gets the video (`200` or `206`), never `406`, and a problem is `application/problem+json` whatever the client accepts. This differs from the JSON endpoints, which answer `406` (Section 11.6).
- **The text of `416` describes only one of its two causes.** Its fixed `detail` says that the range starts after the end of the video. The same text is returned for a suffix of length 0 (`bytes=-0`), which selects no byte for another reason. Clients should rely on the status, the `code` and `Content-Range: bytes */<size>`; the text is kept as it is so that the response contract does not change.
- **Playback and seeking in a browser were verified once, by an automated browser, not by a person.** In step 1.10 Chrome 159 on macOS, driven through Playwright, opened the playback URL of a VP8 WebM and of an H.264 MP4 (90 seconds, 1280x720, about 34 MB each) on an isolated backend. Each played, was moved to 80%, 10% and 50% of its duration and kept playing after every move, and the server answered the browser's `Range: bytes=N-` requests with `206` (TESTING.md, "Browser playback check"). Not covered: other browsers, mobile devices, a person using the player controls, audio, and very long or very large files. The check is not part of the automated suites.
- The stored file is sent as it is: no transcoding, and no check that a browser can actually decode it (the upload validates the container's signature only, Section 10.3).
- **Two last-resort error paths are weaker than the rules above; no current endpoint reaches them.** Found by reading the code on 2026-12-23, not by a test. (a) `GlobalExceptionHandler.handleUnexpected` answers an unexpected failure before the response has started without resetting the response, so headers set before the failure, such as the media headers, could stay on the problem. (b) When one of Spring MVC's own exceptions arrives after the response has started, the inherited `ResponseEntityExceptionHandler` only logs `Response already committed. Ignoring: <exception>` at `WARN`, with the exception's message, and the connection is not closed. Both need fixing before an endpoint can fail in one of these ways.

### 11.8 Folders (backend)

> **Status: approved on 2026-12-26 as Phase 1, step 1.12.** Built: everything in this section, and the interface. The user-facing rules are in [PRODUCT.md, UC-19](PRODUCT.md).

**Data.** One new table and one new column in `core`, in a new Flyway migration (`V3`). Existing videos stay as they are, in no folder.

| Table | Column | Null | Constraint |
|-------|--------|------|------------|
| `folders` | `id` | no | primary key (UUID generated by the backend) |
| | `name` | no | stored trimmed; 1–100 characters; no control characters |
| | `parent_id` | **yes** | foreign key to `folders(id)`, `ON DELETE CASCADE`. `NULL` means a course |
| | `created_at` | no | set by the application's `Clock` |
| `videos` | `folder_id` | **yes** | foreign key to `folders(id)`, `ON DELETE SET NULL`. `NULL` means in no folder |

- **Unique names:** a unique index on `(parent_id, lower(name))` with `NULLS NOT DISTINCT`, so that two courses, whose `parent_id` is `NULL`, cannot share a name either. The database decides, so two simultaneous requests cannot both succeed.
- **Two levels:** checked by the service when a folder is created: its parent must be a course. A folder never changes its parent, so a course stays a course and the check cannot become wrong later. The parent is locked while the folder is created (`SELECT … FOR UPDATE`), so it cannot be deleted in between.
- **Deleting is one statement:** the database removes the inner folders and sets `folder_id` to `NULL` for their videos, all or nothing. Video files and ingestion jobs are not touched. The folder is locked before its contents are counted: a video or a folder that arrives at the same moment waits, and is then refused by the foreign key, so nothing enters a folder unnoticed after it was found empty.
- **Plain SQL:** `JdbcFolderRepository` uses Spring's `JdbcClient` instead of JPA. Its queries lock rows, count across two tables and rely on the cascades above, which an entity would not make simpler. It shares transactions with the JPA repositories.
- **Index:** `videos (folder_id)`, for listing a folder and for the foreign key.

**API.**

| Method | Path | Purpose | Success |
|--------|------|---------|---------|
| `GET` | `/api/v1/folders` | All courses and folders, by name: `{items: [{folderId, name, parentId, videoCount}]}` | `200` |
| `POST` | `/api/v1/folders` | Create, from `{name, parentId}`; `parentId` is `null` for a course | `201` + `Location`, `{folderId, name, parentId}` |
| `PATCH` | `/api/v1/folders/{id}` | Rename, from `{name}` | `200`, `{folderId, name, parentId}` |
| `DELETE` | `/api/v1/folders/{id}` | Delete, only if empty | `204` |
| `DELETE` | `/api/v1/folders/{id}?withContents=true` | Delete with its inner folders; the videos stay, in no folder | `204` |
| `PUT` | `/api/v1/videos/{id}/folder` | Move a video, from `{folderId}`; `null` takes it out of its folder | `204` |

Changes to existing endpoints, none of which breaks a client:
- `GET /api/v1/videos` accepts `folder=<id>` (videos directly in that folder) or `folder=none` (videos in no folder). Without it, the list holds every video, as today.
- `POST /api/v1/videos` accepts an optional `folderId`. If that folder no longer exists when the file has arrived, the video is saved in no folder instead of discarding a long upload. The answer contains the `folderId` that was used.
- A video in the list and in the details also has `folderId`.

`videoCount` counts the videos directly in a folder; the frontend adds up a course. The list is not paged, because the sidebar needs all of it. The number of folders is not limited, which is acceptable only while the API is on a trusted network (Section 17.7).

**Why the server decides whether a folder is empty.** The frontend knows the counts, but they can be out of date: a video may have been added in another window. A plain `DELETE` therefore refuses a folder that has contents, and the answer carries the current counts for the message to the user. Only the confirmed request says `withContents=true`.

| Cause | Status | `code` |
|-------|--------|--------|
| Name empty, too long or with control characters | `400` | `INVALID_FOLDER_NAME` |
| Parent is not a course | `400` | `FOLDER_TOO_DEEP` |
| Id not a canonical UUID | `400` | `INVALID_FOLDER_ID` |
| A query or path parameter that the endpoint does not accept, such as `withContents=yes` | `400` | `UNEXPECTED_PARAMETER` |
| Body missing or not valid JSON | `400` | `BAD_REQUEST` |
| No folder with this id, or no such parent | `404` | `FOLDER_NOT_FOUND` |
| Name already used in the same place | `409` | `FOLDER_NAME_TAKEN` |
| Folder has contents, and `withContents=true` was not sent | `409` | `FOLDER_NOT_EMPTY`, with `videoCount` and `folderCount` including inner folders |

Database failures, the problem format and the logging rules are those of Section 11.6. Folder names are user text: like titles, they stay out of logs and of `toString()`.

### 11.9 Thumbnail and duration from the server

> **Status: approved on 2026-12-26 as part of Phase 2.** Choosing and keeping the picture in the ai-service is built (step 2.8). The internal endpoint and the backend's client for it are built (step 2.13a, Section 11.2); taking it over into the backend's database is built (step 2.13b), but nothing starts it yet (step 2.16). Showing it comes in step 2.19. Until then the browser reads both from the video file (`VideoThumbnail` in the frontend).

**Why.** Today every visit makes the browser open the video itself and seek in it, which is slow for a large file and is repeated for every card. A frame saved once is a small image that the browser can keep.

**Who does what.** Reading a video needs a media decoder, and the file is untrusted. That work already belongs to the ai-service, whose first pipeline step runs `ffprobe` (Section 6.2). The backend stays without a decoder and stays the only service that writes to the video storage and to `core`.

1. The **Probe** step also takes one frame. It comes first, so the image and the duration are ready before the slow steps begin.
2. The job's status answer says that they are ready. The backend, which already polls it, fetches the image from a new internal endpoint, `GET /v1/index-jobs/{jobId}/thumbnail`.
3. The backend checks its size (at most 1 MB) and its JPEG signature, and stores it in its database (*changed on 2026-12-30; before, it was planned as a file*). The duration is saved with the status of the job and not with the picture (*changed on 2026-12-29*), because it can still change while the job runs.

**Which frame** *(changed on 2026-12-27, approved; before, it was the first of three frames that was not almost black).* `ThumbnailMaker` (`app/indexing/thumbnail_maker.py`):

1. ffmpeg takes one frame at 5%, 10%, 25%, 50% and 75% of the duration. Positions less than half a second after the one before are left out, and of a video of up to one second only the beginning is used.
2. Each is made grey and fitted into 320 x 320, so all are judged at the same size.
3. Frames with a contrast (standard deviation) or an average brightness below 5 (of 255) are refused. Contrast does most of the work: a good dark slide can be darker than a fade that shows nothing. There is no upper brightness, because a good white slide can average 254.
4. The sharpest one wins, by the variance of the Laplacian; the earlier one if two are equal. There is no minimum: a soft picture is better than none.
5. ffmpeg takes the same position again as a JPEG, at most 640 pixels wide and 1280 high, upright, in the video's proportions and never enlarged. If it is larger than 1 MB (1,000,000 bytes), two lower qualities are tried.

The two thresholds are starting values from a few examples, no guarantee of a good picture. Sharpness prefers a slide full of text to a face, and strong noise counts as detail. The measures are plain Python: about 10 ms for a frame, with the same result as OpenCV, which would add about 91 MB with NumPy. To be reconsidered if Phase 3 needs NumPy anyway.

*Limits:* 20 s for each run (`FFMPEG_TIMEOUT_SECONDS`) and 60 s for the whole thumbnail (`THUMBNAIL_MAX_SECONDS`), of which the time of one run is kept for the JPEG. ffmpeg runs under the rules of the Probe step (Section 6.2) and answers into memory: there are no temporary files.

*Points that are not square.* The file's claim (SAR) is taken into account between 1:10 and 10:1 and otherwise ignored. The picture is resized in one step. Measured on the developer's Mac: stretching first and shrinking afterwards used up to 1.5 GB for a 4096 x 2160 video with a false SAR, one step 155 MB. *Not limited:* what decoding itself needs, about 520 MB for one 8192 x 4320 frame, and a stream that changes its size after the beginning, which the Probe step does not see. A real limit on memory needs a container.

**Where it waits.** `retrieval.thumbnails` (migration `0004`): `job_id` and `jpeg`, 1 to 1,000,000 bytes, checked by the service and again by the database. A repeated attempt of the job replaces the row, and leaves it as it is if it finds no picture. It is saved in its own short transaction, together with the job's row and only while the job runs.

- *Ownership:* the ai-service owns this copy, the backend the final one in `core.video_thumbnails`.
- *Retention:* the row is needed only until the backend has stored the picture. Nothing removes it yet. The ai-service is not told of the transfer; step 2.18 removes the row with the video's other data. Until then every job keeps at most 1 MB. Removing the job removes it.

**Taking it over** (`VideoThumbnailService`, *step 2.13b*). It gets the state of a job that the ai-service has just sent, whose video is already checked (Section 11.2).

1. Is the picture wanted? It is, if its job is the latest one of the video and has not given a picture yet. This only saves useless downloads.
2. Download it. No transaction is open, and no database connection is held.
3. In one short transaction: lock the video, ask again whether the picture is wanted, and store it.

- **A. The picture of an older job never replaces that of a newer one.** The lock and the second question are enough for this.
- **B. Once a newer job is committed, no picture of an older one is stored any more.** This also needs whoever creates the job to lock the video first (rule for step 2.17). The lock (`FOR NO KEY UPDATE`) does not stop an insert by itself: the foreign key of the new job only takes `FOR KEY SHARE`, and the two do not exclude each other. Breaking the rule would do little harm, because all jobs of a video see the same file.
- The first picture of a job stays, even if the ai-service finds another one in a later attempt. The job may have failed afterwards: its picture still shows the video.
- Nothing in it removes a picture. After a failure or a crash the video has the old picture or the new one, and the next transfer of the job does what is missing. This also holds if the outcome of the commit is unknown.

**Why in the database and not as a file** (*decided on 2026-12-30*). A file and a row share no transaction. Tried with both ways: with files, a crash left files that nobody refers to, and the obvious clean-up after a failure deleted a file that another transfer had just referred to. In the database none of these cases exists, and deleting the video removes the picture in the same transaction. The price, measured on the developer's Mac:

| | |
|---|---|
| Reading a picture of 60 KB / 1 MB | 0.64 / 5.3 ms, from a file 0.45 / 0.78 ms |
| 1,000 pictures of 60 KB | 61 MB in the database, 64 MB of WAL; a backup grew from 3 to 71 MB and took 3.8 s |
| Replacing a picture | 65 KB of WAL; the space of the old one is used again after a vacuum |
| Ten readers at once, ten connections | about 2,700 pictures of 60 KB in a second |

The pictures are in a table of their own, so listing videos never reads one (a test counts the blocks). A separate storage for them is worth another look when they become the larger part of a backup that takes too long, when pictures get larger than about 256 KB or a video gets several, or when a public deployment wants to serve them from a CDN. *These limits are proposals, not measurements.*

**A job that a picture came from cannot be deleted** while the picture exists: the foreign key has no `ON DELETE` action. So a later clean-up of old jobs has to leave that job, and cannot take the picture of a video that still exists.

**What the signature shows:** the file begins and ends like a JPEG. Client and database check it. It does not show that the picture is valid.

**API.**
- `thumbnailUrl` in the list and in the details: `null`, or `/api/v1/videos/{id}/thumbnail`.
- `GET /api/v1/videos/{id}/thumbnail`: `200` with `image/jpeg`, and a cache header so that the browser does not ask again on every visit; `404 THUMBNAIL_NOT_AVAILABLE` while there is none.

**Failures.** A video without a usable frame is still indexed: a missing thumbnail never fails the job, whether no frame was suitable or ffmpeg failed. A shutdown puts the job back, and a database that cannot save the result is a temporary problem. *Known limit:* if the disk fails for a moment, just while the thumbnail is made, the video stays without one. The frontend then shows the icon, as today. While `thumbnailUrl` is `null`, it keeps reading the frame from the video.

**Alternatives.** Running `ffmpeg` in the backend would give the image right after the upload, but puts a decoder for untrusted files into the service that holds the database and the storage. Letting the browser send a frame with the upload needs no decoder, but the server would have to trust the client's image, and other clients would send none.

---

### 11.10 Deleting a video and searching by title

> **Status: approved on 2026-12-26 as Phase 1, step 1.13. Built.**

**Deleting a video.** `DELETE /api/v1/videos/{id}` → `204`.

- **Order:** the rows first, then the file. One transaction locks the video, deletes its thumbnail (*since step 2.13b*), its ingestion jobs and then the video itself. The file is deleted only after the commit succeeded. The other order could leave a video in the library whose file is gone.
- **If deleting the file fails,** the video is already gone for the user, so the answer stays `204`. An error with the storage key is logged, and every start of the backend tries again (*since step 2.13d*, Section 10.5). This is the rule of Section 10.4: a file without a row is better than a row without a file.
- **If the outcome of the commit is unknown,** the file is kept, the answer is an error, and the log names the video. If the deletion had succeeded, the next start deletes the file. The same happens if the backend is killed at that moment (Section 10.5).
- **While the video is processed** (its job is `SUBMITTED` or `PROCESSING`) the answer is `409 VIDEO_IN_PROCESSING`. This cannot happen before Phase 2. From Phase 2 on, deleting must also remove the video's index, thumbnail and other derived data (Sections 5.7, 11.1 and 11.2).
- **No migration.** The service deletes the jobs itself. The foreign key without `ON DELETE` stays, so nothing else can delete a video by accident.
- **Permanent.** There is no recycle bin. The interface therefore always asks first, and names the video.
- An id that does not exist, or no longer does, is `404 VIDEO_NOT_FOUND`.

**Searching by title.** `GET /api/v1/videos?title=<text>`, together with `page` and `size`.

- It finds the videos whose title contains the text, in any letter case, newest first. It does not search what is said or shown in a video: that is Phase 3 (`POST /api/v1/search`).
- The text is 1 to 200 characters after trimming, without control characters; otherwise `400 INVALID_TITLE_SEARCH`. It is a bound parameter and is compared as plain text, so `%` and `_` have no special meaning. It stays out of the logs, like titles.
- **No index.** PostgreSQL reads all titles. That is enough for a personal library; a trigram index (`pg_trgm`) can be added when a measurement asks for it.
- **Together with `folder`,** the search covers only that place. The interface does not use this.
- **Interface:** the search box of the library, after Enter. It searches the whole library, whichever folder is open, and shows for each video where it is. Courses and folders whose name matches are shown too; the frontend already has all of them. The text is part of the address, so a refresh and the back button keep it.

### 11.11 Renaming a video

> **Status: requested on 2026-12-26, part of Phase 1, step 1.13. Built.**

`PUT /api/v1/videos/{id}/title`, from `{title}` → `204`.

- The rules are those of the title at the upload: 1 to 200 characters after trimming, at least one visible, no control characters; otherwise `400 INVALID_TITLE`. Two videos may have the same title.
- `404 VIDEO_NOT_FOUND` if there is no such video.
- Only the title changes: the file is stored under the video's id. Renaming is therefore allowed also while the video is processed.
- No migration.

## 12. Gradual Introduction of RabbitMQ

**Until the triggers below occur: no broker.** Reliability comes from the DB-backed job tables, the dispatcher and idempotency (Section 5). In effect, `core.ingestion_jobs` already works like a **transactional outbox**: the "message" (job) is written in the same transaction as the business change (video), and a background process delivers it.

**Introduce RabbitMQ only when at least one of these becomes a real, observed problem:**

- Polling ai-service for job status creates noticeable load or latency.
- We need several independent worker types or GPU workers scaled separately, beyond what DB claiming handles comfortably.
- We need fan-out: several consumers reacting to the same event (e.g. thumbnails, notifications).
- Throughput needs backpressure and routing features that DB polling does not provide well.

**Later design (when triggered, with approval):**

```mermaid
flowchart LR
    T[("core.ingestion_jobs<br/>outbox")] --> D["backend dispatcher"]
    D -->|"publish<br/>video.index.requested"| X{{"exchange:<br/>visual-memory"}}
    X --> Q1[["queue:<br/>ai.index-requests"]]
    Q1 --> W["ai-service<br/>indexing worker"]
    W -->|"publish<br/>video.index.completed / failed"| X
    X --> Q2[["queue:<br/>backend.index-results"]]
    Q2 --> B["backend result consumer"]
    Q1 -.->|"after max retries"| DLQ[["dead-letter queue"]]
```

- The dispatcher's **delivery mechanism** changes (publish instead of HTTP POST); the job table, `jobId` idempotency and state machine stay the same — the migration is small by design.
- Polling is replaced by result events; search stays synchronous REST.
- Consumers remain idempotent (keyed by `jobId`), since a message may be delivered more than once.

---

## 13. Development and Testing Environments

### 13.1 Local development

- `infra/docker-compose.yml` runs **PostgreSQL + pgvector** (and later RabbitMQ). Services can run either in Compose or directly from the IDE against the Compose database.
- After the database container starts, `infra/scripts/db-bootstrap.sh` creates the service roles and schemas, with the passwords from `.env`. It reads that file as text and never executes it, and it accepts only plain values for the four settings it needs (letters, digits and `_ - . , : / @ % + =`): a shell and Docker Compose, which reads the same file, do not agree on quotes, spaces, `$` and `#`. It is idempotent and can be run again at any time; `infra/postgres/bootstrap/verify-roles-and-schemas.sql` checks the result (read-only). An integration test (`test_database_permissions.py`) loosens a role attribute, `CONNECT` for `PUBLIC`, `CREATE` on `public` and what is logged about an error (Section 6.6), expects the verification script to fail exactly the checks that cover them, runs the bootstrap again and expects every check to pass.
- Configuration via environment variables only; `.env.example` is committed, `.env` is not.
- **A rejected ai-service configuration names settings, never values.** pydantic's error for a rejected setting quotes the rejected input by default: a secret typed into the wrong variable, or, when a rule that compares settings fails, the two ends of the whole input, which can include the start of the password. `Settings` turns that off (`hide_input_in_errors`), so the error's text, a traceback, and what the service start and the Alembic command line print when they refuse to start hold no part of a value. The limit: the error object still carries the input (`errors()` and `json()` return it unless called with `include_input=False`). No code of the service reads it; code that ever reports this error in a format of its own must leave the input out.
- Database address is configurable on both services (`DB_HOST`, `DB_PORT`). Defaults target the host-mapped Compose port (ai-service `127.0.0.1:5434`, backend `localhost:5434`). Containers must set `DB_HOST` to the database service name and `DB_PORT` to `5432`, and the backend's needs `SERVER_ADDRESS=0.0.0.0`; both services need their allowed host names (Section 11.3); the same applies to `AI_SERVICE_BASE_URL` for the backend.
- Spring profiles: `dev`, `test`. Python: `pydantic-settings` with an `APP_ENV` variable. *Status after Phase 1:* the backend defines no Spring profile; it is configured by environment variables only, and its tests override properties through a test-only `config/application.properties` (TESTING.md).
- Job timing (dispatch interval, claim timeout, backoff, max attempts) is configurable, with short values in tests.
- Model files and datasets are downloaded by explicit scripts into git-ignored folders; nothing large is committed.

### 13.2 Dependency pinning and isolation

| Service | Decision / proposal |
|---------|---------------------|
| backend | **Maven Wrapper** (`./mvnw`) committed; Java 21 enforced (e.g. Maven Enforcer); dependency versions from the Spring Boot parent BOM; plugin versions pinned. *Status after Phase 1:* there is no Maven Enforcer rule; Java 21 is set through the `java.version` property of the Spring Boot parent and is the JDK that CI installs |
| ai-service | **uv**: Python 3.11 (`requires-python = ">=3.11,<3.12"`, `.python-version`) in the project-local `.venv`; dependencies declared in `pyproject.toml` (runtime + `dev` dependency group), exact versions and hashes locked in the committed **`uv.lock`**; install with `uv sync`, run with `uv run` |
| containers | Base images pinned to explicit version tags |

### 13.3 Testing strategy

| Level | backend | ai-service |
|-------|---------|-----------|
| Unit | JUnit 5 + Mockito (*status after Phase 1:* JUnit Jupiter 6, which the Spring Boot 4.1 parent manages); domain and application layers with fakes. `RetryPolicy` backoff and state transitions with a fixed `Clock`. | pytest; pipeline steps (incl. OCR de-duplication and segment alignment), RRF fusion, agent nodes with fake encoders/OCR/LLM |
| Integration | Testcontainers PostgreSQL; JPA, Flyway migrations, controllers (MockMvc). **Range requests:** `206` + correct `Content-Range`, full `200`, `416`, `404`. | Testcontainers PostgreSQL + pgvector; repositories, Alembic migrations, API via FastAPI `TestClient` |
| Reliability (MVP) | Dispatcher against a stubbed ai-service (WireMock): retry on `5xx`/timeout, no retry on `400`, `FAILED` after max attempts, resubmit on `404` during polling. **Claim persisted:** after TX1 commits, a second dispatcher cycle does not pick the claimed job; a job whose claim timed out (simulated crash during the HTTP call) becomes due again. **No open transaction during HTTP** (verified by a slow stub while another transaction updates the same row). **Idempotent outcome:** TX2 updates are no-ops when the job is no longer `PENDING`. | Intake: row committed before `202`; duplicate `jobId` returns the existing job without new work; `409` on payload mismatch. Worker: claim committed before processing; startup recovery resets orphaned `RUNNING` jobs and fails those over max attempts; **processing the same job twice yields identical segments** (no duplicates). |
| Contract | client tests against a stubbed ai-service built from its OpenAPI | schema tests ensuring responses match the published OpenAPI |
| End-to-end | smoke test via Compose: upload a tiny fixture video → wait for `INDEXED` → search by a **spoken phrase** and by **on-screen text** → result has correct `videoId`, `playbackUrl`, `startMs`/`endMs` → `GET playbackUrl` with `Range` returns `206`. Includes restarting ai-service mid-job and verifying the job still completes. | |
| Demo player | manual checklist (search, click moment, seeks to start, pauses at end); optional browser test later | |
| ML evaluation | — | separate `training/` evaluation command; not part of the fast unit-test suite |

- Test fixtures are **tiny generated videos** (a few seconds, created with ffmpeg), including one with **burned-in text** (ffmpeg `drawtext`) for OCR and one with generated speech or a tone-only track — no private data.
- Tests never touch the dev database; each run gets a fresh Testcontainers database.
- How to run every suite, including the end-to-end tests of the backend jar, the ai-service and an isolated database (`uv run pytest -m e2e` after building the backend jar): see [TESTING.md](TESTING.md).
- Slow tests that load real models are marked and run separately from the fast suite.

---

## 14. Error Handling and Observability

### 14.1 Error handling

- **Validation errors** → `400` Problem Details with field details. *Status after Phase 1:* the implemented endpoints answer with a stable `code` and a fixed `detail` text and no per-field list, so that nothing a client sent is echoed (Section 11.5). **Not found** → `404`. **Conflicts** (e.g. deleting a video mid-indexing, `jobId` reused with a different payload) → `409`. **Unsatisfiable range** → `416`. **AI service unavailable** during search → backend returns `503` with a clear message; it never leaks stack traces.
- **Domain exceptions** are typed (`VideoNotFoundException`, `IndexingFailedError`, …) and mapped to HTTP in one place per service. The backend's upload mapping, the shared problem format and the errors Spring MVC does not handle are described in Section 11.5; the catalog endpoints' mapping is in Section 11.6.
- **Background failures are recorded, never swallowed:** submission errors in `ingestion_jobs.last_error` with the attempt count; pipeline failures in `index_jobs` with `current_step` and a sanitized `error_message`.
- **External calls** (ai-service from backend, LLM from ai-service) have timeouts; the agent degrades to baseline results if the LLM fails, and says so in the response.
- **Playback** errors mid-stream (client disconnects) are logged at debug level, not as errors.

### 14.2 Observability

| Concern | Phase 1 | Later (when needed) |
|---------|---------|--------------------|
| Logs | Structured JSON logs; `X-Request-ID`, `jobId`, `videoId` in every relevant line | Central log aggregation |
| Health | backend: `/actuator/health/liveness` (application state only — never PostgreSQL or ai-service), `/actuator/health/readiness` (application state + own DB), `/actuator/health/ai-service` (ai-service readiness only); the root `/actuator/health` aggregates everything and is therefore `DOWN` while the ai-service is unavailable — it is a diagnostic view, not a probe. Components are shown, details never. ai-service: `/health` (liveness), `/health/ready` (DB and worker alive; later models loaded) | Readiness gates in Compose |
| Metrics | Request latency; search latency; **job metrics**: pending job count and age of oldest `PENDING`, submission attempts/failures, jobs recovered at startup, duration per pipeline step (incl. OCR) | Prometheus + Grafana dashboards |
| Tracing | Correlation ID propagation | OpenTelemetry distributed tracing |
| Agent | Log each LangGraph node, tool call, attempt count and token usage | LLM tracing tool if needed |

**Status (note added 2026-12-22, step 1.10).** The table is the approved design and is unchanged. Of its "Phase 1" column the health endpoints exist, delivered in Phase 0; steps 1.1 to 1.9 added nothing to this table. Step 1.10 added the backend's part of the logs row, approved on 2026-12-22 as a separate change:

- **JSON logs.** The backend writes every log event as one JSON object per line in the Elastic Common Schema (ECS), with Spring Boot's own structured logging (`logging.structured.format.console=ecs`); no dependency was added. The tests log the same way: a JUnit extension (`ApplicationLogging`, registered for every test class) sets logging up from `application.properties` before the first test class runs, and the tests read the log as parsed JSON (`LogEvents`, docs/TESTING.md). The ai-service's logs are unchanged.
- **`X-Request-ID`.** `RequestIdFilter` runs at the highest filter precedence, which only Spring Boot's character-encoding filter shares (it logs nothing), for every request, the error-page dispatch included, and gives the request a new random UUID: in the `X-Request-ID` response header, and as `http.request.id` (an ECS field) in the logging context (SLF4J MDC) while the request runs; it is removed however the request ends. The error page reuses the identifier of the request it answers. A client's `X-Request-ID` is ignored: it is never answered back or logged. The one handler that resets a response that has not started (`VideoCatalogExceptionHandler`, for a stored file that cannot be read or a response that cannot be written) sets the header again. The other resets in Spring MVC, Spring Boot and Tomcat were inspected: the only one that can happen in this application is Tomcat's (`ErrorReportValve`), for a recorded failure that no page answered, such as an error page that fails itself; that answer has no identifier. This was established by reading the code, not by a test. Problem bodies do not contain the identifier.
- **No completion log.** No line is logged per request. The identifier is attached to the events the backend already logs during a request (server errors, the ai-service client's warnings, upload and storage warnings); a request that logs nothing leaves no trace in the log, and its identifier is only in the response.
- **Limits.** A request that Tomcat rejects before any filter runs (a malformed request line or URI, for example) gets no identifier, and Tomcat's own events logged outside the filter (such as its report of an exception that escaped the application) carry none. The logging context belongs to the thread: it is not carried to other threads, nor to the ai-service. Today every request is handled on one thread (no endpoint is asynchronous) and the backend runs no background work. `jobId` and `videoId` are not separate log fields; some messages name the video.
- **The startup line with a path.** At startup the storage logs the absolute path of the video storage directory once (`Video storage directory: …`). It is kept as a local-development exception: it is the operator's own setting, logged once, and the only evidence in the log of where a relative setting resolved; the end-to-end tests rely on it. Spring Boot's own startup line already shows the jar's path, the user name and the working directory. Risk: the log reveals the machine's user name and directory layout. To be revisited before logs leave the machine. Request-time log lines never contain paths.

Metrics, tracing, external monitoring and correlation across the two services are deferred and will be decided when Phase 2 is planned.

---

## 15. Delivery Phases

Each phase is a set of small steps, each approved before implementation.

| Phase | Scope | Exit criterion |
|-------|-------|----------------|
| 0 | Architecture approval; repo tooling; Compose with PostgreSQL + pgvector | `docker compose up` gives a working DB |
| 1 | backend skeleton (Maven Wrapper): upload, video catalog, file storage, `core` schema; ingestion job committed as `PENDING` with the video; **content endpoint with Range** | Upload, list, and seek-play a video in a browser; tests green incl. Range tests |
| 2 | ai-service skeleton: health, `retrieval` schema, **idempotent durable intake + single worker with startup recovery**, indexing pipeline with fake encoders/OCR/ASR. backend **dispatcher (persisted claims) + poller** with retry/backoff. | Job lifecycle works end-to-end with fakes; MVP reliability tests (idempotent retries, restarts, persisted claims) green |
| 3 | Real encoders, **OCR** and ASR; baseline hybrid search across all five modalities; search results include `playbackUrl`, `startMs`, `endMs`; **minimal demo player** | Search by spoken phrase and by on-screen text returns playable moments |
| 4 | Evaluation set + baseline metrics measured and recorded (overall and per modality) | Baseline report committed |
| 5 | Agentic RAG with LangGraph | Grounded answers with cited, playable moments |
| 6 | Custom moment-retrieval model: train, evaluate, compare | Adopted only if it beats baseline |
| 7 | RabbitMQ — only if Section 12 triggers occurred | Same guarantees, delivered via broker |
| As needed | Reliability increments from Section 5.6 (leases, heartbeat, fencing) — only when moving beyond a single worker | Concurrency tests: two workers never process the same job; stale worker's writes rejected |

**Status of Phase 0 (note added 2026-12-22):** complete. The row above is the approved scope and is unchanged. In practice the phase also delivered runnable skeletons of both services with their own database access, health communication between them, and the CI pipeline; the record is in [PROCESS.md](PROCESS.md), Phase 0. Phase 1 is in progress; see the status block at the top of this document.

**Status of Phase 1 (note added 2026-12-22, step 1.10):** steps 1.1 to 1.9 are complete and step 1.10, the final verification, is being closed. The row above is the approved scope and exit criterion and is unchanged. Against that criterion: upload and listing are covered by the automated suites, and "seek-play a video in a browser" was verified once by an automated browser (Section 11.7), not by a person, because Phase 1 has no user interface; the minimal demo player belongs to Phase 3. Structured JSON logs with `X-Request-ID`, which the design placed in Phase 1, were added to the backend in step 1.10 (Section 14.2). Two other things the design placed in Phase 1 were not built in it: metrics, and correlation ID propagation between the services (both deferred). The system has no authentication, authorization or rate limiting and must stay in a trusted local environment until those protections exist (Section 17.7).

**Step 1.11 added to Phase 1 (approved 2026-12-26):** a web frontend for upload, the library and playback, designed in [FRONTEND.md](FRONTEND.md). Step 1.10 is complete (`280cdc2`). The backend scope and the exit criterion of the row above are unchanged, no other phase changes, and Phase 1 closes after step 1.11.

**Phase 1 is complete (note added 2026-12-26):** steps 1.12 (Section 11.8) and 1.13 (Sections 11.10 and 11.11) were added too. The summary is in PROCESS.md.

**After the phases (note added 2027-01-01):** opening the system to others is a milestone of its own, with a first beta of 50 users. It is recorded in Section 17.12, has no date and is not approved for building.

**Phase 2 planned (note added 2026-12-27):** 22 steps, listed in [PROCESS.md](PROCESS.md#phase-2--background-processing-and-indexing). The row above and its exit criterion are unchanged. Added to it: the thumbnail and duration (Section 11.9), the decisions of Section 5.7, and showing the status in the web frontend.

---

## 16. Open Decisions

Decided:

- **Java build tool — Maven with Maven Wrapper.**
- **Python dependency management — uv** with `pyproject.toml` and a committed `uv.lock` (see Section 13.2).
- **Backend → ai-service HTTP client — Spring RestClient** (synchronous, JDK `HttpClient`), see Section 11.3.
- **ai-service readiness — synchronous, direct psycopg connection per probe with a socket-level deadline** (async psycopg evaluated and rejected), see Section 11.4.

- **Language of the first AI pipeline and its evaluation — English first** (approved 2026-12-22 as product direction), see Section 17.2. Hebrew and cross-language support stay deferred until the English pipeline is built and measured.

Still open (each needs approval before or during the relevant phase):

1. **Base Java package name** (placeholder: `dev.visualmemory`).
2. **Visual and text encoder models** (CLIP-family variant; text embedding model) — chosen by baseline evaluation.
3. **OCR engine** and its language support; CPU vs GPU.
4. **ASR model** and whether it runs on CPU or GPU locally.
5. **LLM provider** for agentic mode (hosted API vs local model).
6. **Evaluation data:** which public benchmark(s) — license must permit use — and/or a self-labelled set.
7. **Segment length, overlap, and keyframe / OCR sampling rate.** *Starting values for length and overlap (10 s and 2 s) were approved on 2026-12-27; Phase 4 compares them with others.*
8. **Job timing defaults:** dispatch interval, claim timeout, backoff cap, max submit attempts, max processing attempts (lease length and heartbeat interval once leases are added). *Decided on 2026-12-27: at most 3 processing attempts.*
9. **Full-text search language configuration** (e.g. `simple` vs language-specific). *`simple` was chosen on 2026-12-27 for Phase 2; it is reviewed by measurement in Phase 3.*
10. **Type checker / linter** for Python, and static analysis for Java. *Decided on 2026-12-27: Ruff is the linter and formatter for Python. The type checker, and Java, stay open.*

Added on 2026-12-22 with the long-term direction (Section 17). None of these changes an approved phase. Decisions 11 and 12 record alternatives for Phases 5 and 6. Both phases stay as planned in Section 15, and whether a change is justified is evaluated before the implementation of each:

11. **Agentic retrieval in Phase 5.** Section 17.3 asks for agents only where they show a measurable benefit over a fixed retrieval pipeline. Alternative on record: Phase 5 includes a comparison against a simpler grounded-answer pipeline. To be evaluated before Phase 5 is implemented.
12. **Task of the custom network (Phase 6).** Section 9.3 names moment retrieval and re-ranking. Section 17.9 keeps that as the plan. Alternative on record: the baseline's failure analysis points to a different task (temporal localization only, multimodal fusion, cross-language alignment). To be evaluated before Phase 6 is implemented.
13. **Video deletion.** `DELETE /api/v1/videos/{id}` is in the target API (Section 11.1), but no phase includes it, and the schema has no delete behaviour (Section 10.1). The approved semantics stay: `409` while processing (Sections 11.1, 14.1) and index removal through ai-service (Section 11.2). Open: the phase, the removal of future derived data (Sections 17.3 and 17.4), and whether a video can be renamed (*decided on 2026-12-26: yes, Section 11.11*).
14. **Transcript, summary and chapter data and API** (Section 17.3): where they are stored, which service owns them, and their endpoints.
15. **Authentication, authorization and ownership model** (Section 17.7), including how existing videos get an owner.
16. **Product frontend technology** (Section 17.6). *Decided on 2026-12-26 for step 1.11: see [FRONTEND.md](FRONTEND.md).* The demo player of Section 8.3 stays plain static HTML; whether the frontend replaces it is decided when Phase 3 is planned.
17. **Multilingual models and configuration** (Section 17.2). English first is decided (see above), so decisions 2, 3, 4 and 9 are first made and measured for English. Open: which models and which full-text configuration serve Hebrew and cross-language retrieval, chosen later by evaluation.
18. **External source model** (Section 17.5): source types, their capabilities, and the SSRF rules for any server-side fetch.
19. **Hosting target, storage backend and processing infrastructure** for a hosted deployment (Section 17.6).
20. **Assessment data model and grading approach** (Section 17.4).
21. **Training data sources and their licences** (Section 17.9).
22. ~~Courses and folders~~ (Section 11.8): **approved on 2026-12-26** as Phase 1, step 1.12.
23. ~~Thumbnail and duration from the server~~ (Section 11.9): **approved on 2026-12-26** as part of Phase 2.
24. ~~Deleting a video and searching by title~~ (Section 11.10): **approved on 2026-12-26** as Phase 1, step 1.13. It settles the phase and the deletion of rows and files in decision 13; the derived data of Phase 2 was settled on 2026-12-27 (Section 5.7).

Added on 2026-12-28 with Section 17.11. None of them changes an approved phase:

25. ~~Which proposals are adopted, and when~~ (Section 17.11, P1 to P15). **Direction and target phase decided on 2026-12-28.** The design and the building of each still need approval.
26. **The outcomes of a search and of an answer** in the API (P1, P3). The cases to be told apart were decided on 2026-12-28 (Section 17.11). Open: names, form, and the threshold for "relevant". It builds on Section 17.10, row 9.
27. **Conversations** (P5). *Decided on 2026-12-28: only the open conversation about the current video; nothing is kept after it.* Whether a history is ever kept stays open.
28. **Analysing a part of a video again because of a question** (P9). *Decided on 2026-12-28: not before the failure analysis of Phase 4.* Open: whether it is allowed at all, who pays for it, and how its results fit the identity of a run (Section 6.4).
29. **Who goes first when a search and the indexing need the same processor** (P12), once real models run on one computer.

Added on 2027-01-01 with Section 17.12. It changes no approved phase:

30. **Production readiness and scalability**, the milestone for a first beta with 50 users: the expected load, the order of its steps, and when it starts. It builds on decisions 15 and 19.

---

## 17. Long-Term Direction

> **Status: product direction, approved as documentation on 2026-12-22. Not approved for implementation.**
> [PRODUCT.md](PRODUCT.md) is the source of truth for user-facing requirements and use cases. This section describes only their engineering implications, so that today's decisions do not block them. It adds no phase, changes no phase in Section 15, and overrides no decision in Sections 1 to 16. The one binding decision in it is English first (Section 17.2), which is recorded under "Decided" in Section 16.
> Where it differs from an earlier section, the earlier section stays in force until the difference is resolved by an approved decision. The known differences are listed in Section 17.10.

### 17.1 How the direction relates to the approved design

The list of capabilities, the status of each and the section that designs it are kept in one place: [PRODUCT.md, Section 3](PRODUCT.md#3-capabilities-and-their-status). This section does not repeat them. It covers only what the capabilities without a phase would mean for the system.

No deferred capability is assigned to a phase here. Assigning one is a roadmap change and needs approval.

**Design rule for the meantime:** current work must not add tables, interfaces, configuration or dependencies for these capabilities. It only has to avoid closing them off. The existing design already keeps the main doors open: storage sits behind the `VideoFileStorage` port (Section 10.2), each service owns its schema (Section 10.1), and models sit behind interfaces in ai-service (Section 4.3).

### 17.2 Languages: English first, Hebrew later

**Approved on 2026-12-22:** the first real pipeline (models, evaluation set and baseline, from Phase 3 on) is built, tested and measured in **English first**. This keeps the first evaluation simple: one language, one set of models, one benchmark. Sections 1 to 15 named no language, so this adds a requirement to the approved phases without changing their scope (Section 17.10, row 8). The user-facing language requirements are in [PRODUCT.md, Section 6](PRODUCT.md#6-languages).

Hebrew and cross-language support are added afterwards, based on measurements. They affect these parts of the design:

| Area | What changes |
|------|--------------|
| Speech recognition | Hebrew accuracy, and speech that switches between Hebrew and English |
| OCR | Hebrew script, and frames with both scripts |
| Embeddings | A text or multimodal representation that places both languages in one space, so that a query in one language finds content in the other |
| Full-text search | The PostgreSQL text configuration (open decision 9) is per language |
| Generation | Summaries and answers in the user's preferred language, with evidence that may be in another language |
| Interface | Right-to-left layout |
| Evaluation | A Hebrew and a cross-language test set, separate from the English one |

Rules: no model is assumed to work equally well in both languages; models are chosen by evaluation; no multilingual infrastructure is built before it is needed. A language column, a per-language index or a translation step is a design decision for that later time.

### 17.3 Summaries, transcripts and grounded answers

**Transcript.** Phase 3 stores transcript text per segment for retrieval (Section 10.1). A transcript view needs the text in reading order with finer timestamps. Whether the per-segment text is enough, or a separate transcript record is needed, is open (decision 14).

**Summary, topics, chapters.** These are generated from the indexed content of one video. Each chapter and each topic must point to the time span it was derived from, in the same way an answer cites moments.

**Grounding rule for everything generated.** Section 7.3 requires an answer to cite moments returned by tools. The direction applies that to summaries, chapters and, later, assessment content, and adds two requirements that Section 7.3 does not have (an explicit "not enough evidence" reply, and marking generated text). Both are listed in Section 17.10, row 9:

- generated text is based on retrieved content of the video, not on the model's general knowledge;
- every timestamp shown to a user comes from stored data, never from model output;
- when the evidence is insufficient, the system says so;
- generated text is marked as AI-generated;
- video-derived text stays untrusted input, as AGENTS.md requires.

**Agents only where they earn their place.** A fixed pipeline (retrieve, then generate from the retrieved moments) is the simplest way to produce a grounded answer. Agentic orchestration is worth its cost and unpredictability where a task needs several steps or tools: multi-step reasoning, choosing between retrieval modalities, checking an answer against its evidence, or guiding assessment and feedback. The direction is to adopt it where it shows a measurable benefit over the fixed pipeline, and not for its own sake. Phase 5 and Section 7.3 stay as approved; how this applies to them is open decision 11.

### 17.4 Knowledge assessment and adaptive learning (deferred)

Deferred until retrieval and evidence grounding are validated, because every part of it depends on them: a question, its reference answer and the feedback all cite video evidence.

What it would add:

- generation of questions from one video, a chapter or a topic, in multiple-choice and open formats, each with stored supporting evidence;
- a reference answer and a grading rubric per question;
- semantic grading of open answers (correct, partially correct, incorrect) with an explanation and a confidence, and an explicit "cannot judge" result;
- feedback that names the misunderstood concepts and links to the supporting moments;
- per-user results over time, used to generate follow-up questions on weak topics.

Quality controls it needs before any user sees it: detection of ambiguous or unsupported questions, a check that each reference answer is supported by the cited evidence, and a measure of grading consistency against human judgement.

It stores personal learning data, so it depends on accounts and on the privacy requirements of Section 17.7. Its data model and grading approach are open (decision 20).

### 17.5 External video sources (deferred)

Direct upload of MP4 and WebM is the only ingestion path. Other sources are deferred until the core pipeline is built and validated.

An external source is not one capability. [PRODUCT.md, Section 7](PRODUCT.md#7-external-video-sources) defines six separate activities, each needing its own permission. The table adds what each means for the system:

| Level | Activity | Touches the media file |
|-------|----------|------------------------|
| 1 | Playback in the provider's official embedded player | No |
| 2 | Reading metadata through a permitted API | No |
| 3 | Navigating to a timestamp in the embedded player | No |
| 4 | Reading an authorized transcript | No |
| 5 | Accessing picture and sound for AI analysis | Yes |
| 6 | Training on the content or creating derived datasets | Yes |

Permission for one level does not imply any other. In particular, being able to play or embed a video (levels 1 to 3) does not permit transcribing it, level 5 or level 6. For YouTube in particular, an arbitrary link must not be assumed to allow full analysis.

Rules. The second exists already; the other two are recorded with this direction:

- no downloader, scraper or mechanism that works around a platform's restrictions is built;
- the system does not fetch user-supplied URLs (AGENTS.md, SSRF). A source integration that needs a server-side fetch requires that rule to be revisited explicitly, with an allow-list of hosts;
- no source-specific tables, interfaces or dependencies are added now.

A later design would describe each source by the levels it really supports, and the interface would show the user exactly those.

### 17.6 From local development to a web application and a hosted deployment

Direction: the product works locally first (Section 13), and a hosted deployment is considered only after that. Section 1 limits the approved phases to one developer machine with no paid cloud resources and no horizontal scaling; everything below is outside them (Section 17.10, row 3). No cloud provider or hosting platform is chosen.

- **Web application.** The library and the video workspace of PRODUCT.md are a product frontend. Its first part, the library, upload and playback, is approved as step 1.11 ([FRONTEND.md](FRONTEND.md)); the rest has no phase. It is separate from the demo player of Section 8.3, which stays a plain static page for Phase 3. The frontend talks only to the backend's public API (Section 11.1), as the demo player does.
- **Storage.** A hosted deployment would move video files to object storage behind the existing `VideoFileStorage` port (Section 10.2), and playback might need signed URLs or a CDN in place of the backend streaming bytes (Section 8.1).
- **Processing.** Indexing is the expensive part. A hosted deployment needs a decision about where models run (CPU, GPU, or a hosted API), and separately scaled GPU workers are one of the triggers of Section 12 for introducing a broker.
- **Constraint that stays:** no paid cloud resource is provisioned without explicit instruction (AGENTS.md).
- **Many users at once:** the milestone of Section 17.12.

### 17.7 Prerequisites for public exposure

The current system is for local development on a trusted network. It has no accounts, no access control and no rate limiting, and Section 11.5 lists what the upload endpoint lacks. **It is not ready for unrestricted public use.** What this means for a user is in [PRODUCT.md, Section 8](PRODUCT.md#8-before-public-exposure).

Before any public exposure, a separate security and operations review must cover at least:

| Area | Requirement |
|------|-------------|
| Identity | Authentication, session handling, and authorization on every request |
| Ownership | Every video, and everything derived from it, belongs to a user; no user can read, search or cite another user's content. This includes vector search and generated answers. |
| Abuse limits | Rate limiting, upload quotas, storage quotas, and limits on processing cost per user |
| Uploads | The existing validation (Section 10.3), plus a decision on malware scanning; media files stay untrusted input to decoders |
| Decoding | An arrangement in which the service that receives jobs cannot control Docker (Section 6.7), with a review of its own |
| Deletion and retention | Removing a video removes its file, its rows in both schemas, and all derived data; a stated retention policy |
| Privacy | What is stored about users and their learning results, and for how long; what is sent to an external model provider, if one is used |
| Transport and secrets | TLS, credential rotation, and secret management suited to a hosted deployment. Today secrets live only in the git-ignored `.env` (AGENTS.md); changing that needs a change to AGENTS.md (Section 17.10, row 10). |
| Operations | Monitoring, alerting, a reserve of free disk space for the database and its WAL (Section 10.2), backup and restore, recovery of failed background jobs, request correlation between the services (Section 11.3; the backend's own request identifier exists, Section 14.2) |
| AI safety | The prompt-injection rules of AGENTS.md, tested against real video-derived text |
| Legal | Terms of use, and the content rights rules of Sections 17.5 and 17.9 |

This list is a starting point for that review, not its result.

### 17.8 Candidate evaluation metrics

Section 9.2 lists the metrics of the approved phases, and they keep their approved definitions. The table below repeats them for context and adds **candidates** for the wider direction. No candidate is a commitment or has a threshold: which ones are used, and what counts as good enough, is decided when each capability is designed. The rule of Section 9.1 applies to all of them: no number is written before it is measured.

| Capability | Candidate metrics |
|------------|-------------------|
| Speech recognition | Word error rate (WER), character error rate (CER), per language |
| OCR | Character and word accuracy on labelled frames |
| Retrieval | Recall@K, MRR, nDCG@K (as in Section 9.2); candidates: Precision@K, and a breakdown per language |
| Moment localization | Temporal overlap (IoU), Recall@1 at IoU thresholds (as in Section 9.2) |
| Cross-language retrieval | The retrieval metrics, with the query and the content in different languages |
| Grounded answers | Groundedness (share of statements supported by the cited moments), citation correctness, rate of correct "not enough evidence" replies |
| Summaries and chapters | Factual consistency with the source, coverage of the main topics, chapter boundary accuracy against human labels |
| Questions without an answer | Share of them that are answered wrongly (false answers), and share of answerable questions that are refused (false refusals), always reported together |
| Confidence | Calibration: how often moments shown with a stated confidence are really relevant; the errors that remain when only the most confident part is answered |
| Repeated events | Precision and recall of the occurrences of one event, and duplicates shown for one occurrence |
| Several tasks in one question | Share of the tasks that were recognised, and that were answered with their own evidence |
| Assessment | Share of questions supported by evidence, ambiguity rate, agreement between automatic and human grading |
| System | Indexing time per video-minute and search latency, p50 and p95 (as in Section 9.2); candidates: answer latency, cost per processed hour, peak memory, model calls per question, and the share of refused requests under a stated load |

### 17.9 Custom neural network: strategy

Section 9 already fixes the principle (baseline first, adopt only if better) and the training-to-inference flow. This section adds the order of work and the limits on data.

**Order:**

1. Build the pipeline with existing pretrained models.
2. Build an evaluation set.
3. Measure the baseline, overall and per modality.
4. Analyse the failures: where and why the baseline is wrong.
5. Choose the task for a custom model from that analysis.
6. Choose or build an authorized dataset for that task.
7. Train, with the reproducibility rules of Section 9.4.
8. Compare with the baseline on the held-out set.
9. Adopt the model only if it is measurably better.

**The task.** Section 9.3 names a moment-retrieval and re-ranking model, and Phase 6 is planned around it. That remains the approved plan. The direction asks that step 5 be allowed to point somewhere else, for example temporal localization only, multimodal fusion, or cross-language alignment. A change of task is a change to Section 9.3 and Phase 6, and needs approval (open decision 12).

**Training data must be authorized.** Allowed sources are datasets whose licence permits the intended use, content the project owns, and content whose owner gave permission. **A video being publicly accessible is not permission to train on it.** User uploads are not used for training unless the user agreed to it explicitly. Dataset choice and its licence are recorded before training starts (open decisions 6 and 21).

### 17.10 Differences from earlier sections

Each line names a place where this direction and an earlier section do not fully agree. The earlier section stays in force until the proposed resolution is approved.

| # | Earlier text | Direction | Proposed resolution |
|---|--------------|-----------|---------------------|
| 1 | Section 9.3 and Phase 6: the custom model is a moment-retrieval / re-ranking model. The same is stated in Section 2.1, the AGENTS.md project goal and the README. | The task should follow from failure analysis | Phase 6 and Section 9.3 stay as planned. The alternative is recorded as open decision 12 and evaluated before Phase 6 is implemented |
| 2 | Phase 5 and Section 7.3: "Agentic RAG with LangGraph", used when the client requests an answer. Agentic RAG is also in the AGENTS.md project goal and the README. | Agents only with a measurable benefit | Phase 5 and Section 7.3 stay as planned. The alternative is recorded as open decision 11 and evaluated before Phase 5 is implemented |
| 3 | Section 1: constraint "single developer machine, no paid cloud resources"; non-goals: accounts, multi-tenant isolation, horizontal scaling, production UI | A hosted product needs all of them changed | No change. They stay in force for the approved phases. Public exposure and hosting need their own approval (17.6, 17.7) |
| 4 | Section 8.3: the player is a plain static page | A full web application | The demo player stays in the plan. The first part of the product frontend was approved on 2026-12-26 as step 1.11 (17.6) |
| 5 | Sections 11.1, 11.2, 7.4 and 14.1 define deletion (`409` while processing, index removal); Section 10.1 says it is not part of Phase 1; no phase includes it. No rename endpoint exists (added on 2026-12-26, Section 11.11). | Users manage, rename and remove their content | Keep the approved semantics; decide the phase, future derived data and renaming (decision 13) |
| 6 | Sections 6.2 and 10.1 store transcript text per segment for search | A readable transcript, summaries and chapters | Future design (decision 14) |
| 7 | AGENTS.md: do not fetch user-supplied URLs | External sources | The rule stays. Revisit it explicitly if a source integration is ever approved (decision 18) |
| 8 | Sections 1 to 16 name no language. Section 10.1 calls the `simple` text configuration a safe default for mixed-language OCR text. | English first for models, evaluation data and the baseline | **Resolved 2026-12-22:** English first is approved (Section 16, decided). The `simple` default is not changed by this |
| 9 | Section 7.2 returns the top results with no relevance threshold. Section 7.3 generates an answer when the attempts run out. Section 11.1 exposes a status, with no failure explanation. | PRODUCT.md asks that search does not present weak matches as good ones (UC-06), that an answer can say "not enough evidence" (UC-10), that generated text is marked, and that a failed video shows a reason and next steps (UC-04) | Treat these as product requirements to be designed when the steps of Phases 2, 3 and 5 are planned. Until then the approved sections stand. *Section 7.3 was changed on 2026-12-28: it no longer answers without sufficient evidence* |
| 10 | AGENTS.md: secrets live only in the git-ignored `.env` | A hosted deployment needs another form of secret management | The rule stays. Change it, with approval, only when a hosted deployment is approved |
| 11 | AGENTS.md: agent tools are read-only. Section 7.3: tools are wrappers over retrieval. | Analysing a part of a video again when the index is not enough (P9) | The rule stays. An agent may at most report which time range lacks evidence. A new analysis would be a job, created outside the agent and within limits (decision 28) |
| 12 | Section 6.4: the identity of a run covers all pictures of a video, and Section 6.3: one job never mixes two settings | P9 would add pictures for one part only | Not possible without changing the identity: the text and the vectors of the whole video would be made again, but not the speech. Details in Section 17.11. To be designed only if P9 is approved |
| 13 | Section 7.2: the score comes from Reciprocal Rank Fusion | A confidence that a user can rely on (P7) | An RRF score only orders results and is not a probability. It is not shown as a confidence. Calibration needs the evaluation set of Phase 4 |
| 14 | Section 6.4: nothing runs in parallel until a measurement asks for it. Section 7.3: one step after the other. | Agent tasks in parallel (P4, P12) | Both stay. Sequential first; parallel only if the measured latency asks for it, and with a fixed limit |
| 15 | Section 7.4: a search is one request without a history | Follow-up questions (P5) | The search API stays without a state. The backend would send the needed earlier turns with the question (Section 17.11) |

### 17.11 Planned directions: questions, evidence and load

> **Status: the directions and their target phases were approved on 2026-12-28. Nothing is built, and nothing may be built from this section alone.** Each item needs a design and an approval of its own when its phase is planned. The scope and exit criteria of Section 15 are unchanged. The user-facing side is in [PRODUCT.md, Section 5.3](PRODUCT.md#53-watching-and-finding), the interface in [FRONTEND.md, Section 7](FRONTEND.md#7-planned-questions-and-moments), the tests in [TESTING.md](TESTING.md#future-evaluation-of-ai-capabilities-not-implemented).
> The design rule of Section 17.1 applies: no table, interface, setting or dependency is added for these ideas now.

#### Which service does what

The boundary of Section 2.1 stays: what needs a model is in the ai-service, the state of the business is in the backend.

| Topic | Backend (Java) | ai-service (Python) |
|---|---|---|
| Access | Who is asking, and which videos they may use. Sends only those `videoIds` | Searches only the `videoIds` it was given, in the query itself and not by filtering the results afterwards |
| Input | Size and form of the request, rate limits, quotas | Checks its own input again; limits the number of tasks and steps |
| Question | Passes it on unchanged | Understanding, rewriting, dividing, retrieval, checking the evidence |
| Conversation | Would own the stored turns, as they belong to a user | Gets the needed turns with the request and stores none |
| Load | Refuses early; passes on a time limit and a cancellation | Limits what runs at once; short queues; says that it is full |
| Answer | Adds titles and playback addresses, drops deleted videos (Section 7.4) | Moments, answer, outcome |

#### Understanding the question (P2 to P5)

- **What the user typed is always searched too.** A corrected or rewritten question adds results and never replaces the original, because an unusual word can be a name, code or a formula. The interface shows a correction that was used.
- **Typing errors and other wording.** Vector search is meant to find a paraphrase. **It must not be expected to repair a typing error.** The lexical search with the `simple` configuration finds neither misspelled nor inflected words, and for the text models of [Zhuang and Zuccon (2021)](https://arxiv.org/abs/2108.12139) one typing error cost semantic search even more than word search (MRR@10 fell by 52% and 36%). Those were other models and written passages; ours are measured in Phase 4. A correction has to come before both searches, so PostgreSQL's trigram extension (`pg_trgm`) helps only if it corrects the question and does not merely loosen the word search.
- **Ambiguity.** The system asks back only if the readings lead to clearly different moments. The options come from evidence that was found, and not from a model's general knowledge. If the user does not choose, the best results of every reading are shown.
- **Several tasks in one question** ("when is AVL explained, and compare it with the red-black tree"). The question is divided into a limited number of tasks. Each has its own evidence and its own outcome, so one task without an answer does not spoil the others.
- **Conversation, for one video only.** "And what does he say after that?" is turned into a complete question with the help of earlier turns. Earlier answers are never evidence: every answer is retrieved anew. The history has a limited length, is untrusted text like the question itself, and is deleted with the video.

#### Retrieval and evidence (P1, P6, P7)

1. **Search** with the five modalities of Section 7.1 and fusion as in Section 7.2.
2. **Rank again.** A pretrained re-ranking model reads the question together with the best candidates. It is a separate step that can be switched off. It is also a fairer opponent for the custom model of Phase 6 than fusion alone.
3. **Check the evidence.** For each statement: does the cited moment support it? Section 7.3 already rejects statements without a citation; this adds that the citation has to fit.
4. **Confidence, or none.** A number is shown only after it was calibrated on labelled questions. Until then the interface shows which signals matched, as Section 7.2 already plans.
5. **Decline** if the evidence is not enough.

Outcomes that have to be told apart (decision 26):

| Outcome | Meaning | What may be said |
|---|---|---|
| Found | Evidence supports the answer | The answer with its moments |
| Not enough evidence | Relevant moments exist, but they do not answer the question | "These moments are about it, but do not answer the question" |
| Nothing relevant found | The video was analysed, and nothing is relevant enough | "Not found in what was analysed" |
| Not analysed | No result of a model for this kind of evidence (`NOT_AVAILABLE`, Section 6.4) | "On-screen text was not analysed for this video" |
| Incomplete | Seconds are missing (Sections 6.3, 6.4), or a part of the work ran out of time | The results so far, and what is missing |
| Clarification needed | Several readings | The options |

A **temporary failure** (overload, a service that is down) is not an outcome but an error, `503`. It must never look like "nothing found".

**What Phase 3 can and cannot do.** Vector search always returns the nearest moments, however far away they are. So "nothing relevant found" needs a threshold, and a threshold needs labelled questions, which the plan has only in Phase 4. In Phase 3 the form of the outcomes, "not analysed", "incomplete" and failures can be exact; the threshold is a marked starting value.

**No outcome says that something did not happen.** This rule is already in force (Section 6.3).

#### When the index is not enough (P8, P9)

1. *P8, within the index:* search again with other words, another modality or neighbouring segments. This is the bounded loop of Section 7.3, and only reads.
2. *P9, in the video itself:* look at one time range again, with denser pictures or a larger size. This is expensive, and possible only while the original file exists. It would be a job with its own limits, never a tool of the agent, and it would share the one worker with the indexing (Section 5.5). Rows 11 and 12 of Section 17.10 say what stands in its way.

What P9 would meet in the code of today (checked on 2026-12-28, step 2.12a):

- `pictures_sha256` covers the times and contents of *all* pictures, and it is the `source` of the run for text and for vectors. Any added picture makes another run.
- Batches are counted by position. In an experiment with the simulated models, an hour with 1,800 pictures got three more in the middle: all 113 batches of text and all 113 of vectors were analysed again. With no change, none was.
- The speech is not repeated: its `source` is the file and not the pictures.
- Pictures belong to a job, and its `evidence_settings` hold for the whole video. A denser part would be a second setting in one job, which `EvidenceStep` answers by starting anew.
- Two ways would be possible later: a run of its own for a time range, so that an index refers to several runs of one kind; or results kept per picture. Neither is prepared for now.

P9 is worth building only if the failures of Phase 4 show that evidence was missing, and not merely ranked too low. Better settings for everybody may be the cheaper answer.

#### Time and repeated events (P10)

- **One occurrence, found several times.** Segments overlap, and one event can be found by its picture and by speech. Results that touch or overlap in time are merged (Section 7.2).
- **Several occurrences.** The same slide after twenty minutes looks identical, but it is another occurrence. Similar results that are far apart in time are grouped for the user and never dropped.
- **"First", "before", "after", "how often"** are calculated by code from stored times. A model may recognise the question, but it does not do the arithmetic. A count is a number of occurrences *found*, and the real one can be higher.

#### Many requests at once (P11 to P13, P15)

Questions are independent requests: each has its own identifier, result, error and cancellation. One slow question does not hold up another.

| Protection | Backend | ai-service |
|---|---|---|
| Too many requests from one source | Rate limit: `429` with `Retry-After`. Per user only once accounts exist; before that for the whole service | |
| Too much work at once | A limit for open calls to the ai-service | A fixed number of searches at once, and a short queue with a maximum length and waiting time. Full: `503` with `Retry-After` and a `code` of its own, at once |
| Time | A deadline for the whole request (Section 11.3) | Gets the remaining time and stops when it is over |
| Cancellation | Has to pass it on; nothing does this by itself | Has to look for it between two steps. A model cannot be interrupted while it works (Section 6.4) |
| Indexing against searching | | One computer runs both. A search could go first between two batches of the indexing (decision 29) |
| Fairness | Quotas per user, with accounts | A turn for each user, so that one long queue does not block the rest (P15) |

**Closing the page is not cancelling the work.** Two different things:

- *In the browser:* the request is dropped, and the interface is free at once.
- *On the server:* the calculation goes on until somebody stops it. Checked on 2026-12-28 with FastAPI and a synchronous endpoint, as Section 4.3 plans them: the client left after 0.2 s, and the endpoint still ran its full second. How the backend notices a client that left was not checked.

So a cancelled question keeps its place in the limit until its work has really ended. Otherwise repeated cancelling would get around the limit.

**What today's code would do under load** (checked on 2026-12-28):

- `/health` shares FastAPI's threads with all synchronous endpoints. With 60 made-up searches of 2 s at once it answered after 1.5 s in place of 0.01 s; with 30 there was no delay. The limit for searches must be well below the number of these threads, or a busy service looks dead.
- The backend's client reports every `5xx` as "unavailable" and does not keep `Retry-After` (`AiServiceHttp`), and the shared problem format knows no `429` (`ApiProblem`). Both have to be extended with the search, to tell "busy" from "down".

None of this is a problem of today, because there is no search yet. No limit is chosen here: the numbers come from measurements with the real models.

An agent's tasks share the budget of their question: time, steps and model calls. They run one after the other first (Section 17.10, row 14).

A counter in memory is enough for a rate limit while there is one backend process. A shared store or a broker needs a measured reason; the triggers of Section 12 are unchanged.

#### Caching (P14)

No cache is planned. If measurements show repeated, expensive work, the rules are:

- **The key contains everything that changes the result:** the question, the active index of each video (step 2.12b), the models and settings, the language and, for answers, the earlier turns.
- **Permission is checked on every request**, before the cache is read. An answer made from several videos is reused only for a user who may see all of them.
- **A new index makes old entries unreachable** because its key is different; nothing has to be searched and removed. Deleting a video removes its entries.
- Failures, incomplete results and refusals because of load are not cached.

#### Target phases and acceptance

"Target" was approved on 2026-12-28. It says when an item is designed and discussed, and does not authorise building it. Limits and thresholds in the acceptance criteria are fixed before the measurement, not after it.

| | Direction | Target | Depends on | Accepted if |
|---|---|---|---|---|
| P1 | Outcomes and declining to answer | Phase 3; the threshold is measured in Phase 4, answers follow in Phase 5 | Decision 26; labelled questions without an answer | False answers and false refusals are both measured, and both below the agreed limit; no text claims that an event did not happen |
| P2 | Typing errors and other wording | Phase 4, after the baseline | Baseline; a set of misspelled and paraphrased questions | Better on that set, and not worse on the correctly written questions |
| P3 | Rewriting and asking back | Phase 5 | LLM provider (decision 5); P1 | Better than the original question alone; clear questions are rarely answered with a question |
| P4 | Several tasks in one question | Phase 5 | P1; decision 11 | Each task has its own outcome and evidence; the limits on tasks and time hold |
| P5 | Conversation about one video | Phase 5, only the open conversation; a kept history is deferred | P3; accounts before any history is kept | Follow-up questions work as well as the same questions written in full; no text from another video or user appears |
| P6 | Re-ranking with a pretrained model | Compared in Phase 4, adopted only if better | Baseline; a model with a suitable licence | Better ranking on the held-out questions, within the agreed latency |
| P7 | Checking evidence; calibrated confidence | Phases 4 and 5 | P1; labelled support for statements | Fewer unsupported statements; the confidence matches the measured share of correct results |
| P8 | Searching again within the index | Phase 5 | Section 7.3; decision 11 | Better than one search at the agreed cost; always ends within its limits |
| P9 | Analysing a time range again | Decided after Phase 4, only if its failure analysis asks for it | Decision 28; P8; rows 11 and 12 of Section 17.10 | Missing evidence is shown to be a main cause of failures; better than a denser index at the same cost |
| P10 | Time and repeated events | Merging and grouping: Phase 3. Questions about time: Phase 5 | Segments (step 2.12b); labelled repetitions | No occurrence is shown twice; separate occurrences stay separate; order and counts are correct for the found moments |
| P11 | Independent questions at once | Phase 3 | The search API | A slow, failed or cancelled question does not change another |
| P12 | Limits and queue in the ai-service | Phase 3 | Real models; decision 29 | Under more load than it can serve, memory stays within its limit, the excess is refused quickly, and the service recovers by itself |
| P13 | Rate limits, quotas, permissions in the backend | Request limits: Phase 3. Accounts, ownership and quotas: before public exposure (Section 17.7) | Accounts (decision 15), for everything per user | Limits hold under parallel requests; no request reaches another user's video |
| P14 | Caching | From Phase 4 on, only if a measurement shows repeated work | Step 2.12b; P13 | Measurably faster; no old result after a new index, and none without permission |
| P15 | Fair turns between users | Deferred, until accounts and a hosted deployment exist | P12, P13 | One user's long queue does not hold up another beyond the agreed limit |

### 17.12 Future milestone: production readiness and scalability

> **Status: recorded on 2027-01-01 as documentation only. Nothing is designed or built, and nothing may be built from this section alone.** It is no phase of Section 15 and changes none. Every item needs a design and an approval of its own.

**Goal:** a first beta with **50 users** who are not the developer, on a hosted system, in which one user can neither see, slow down nor pay with the data of another.

**When:** after the product works locally, and before anybody else gets access. The prerequisites of Section 17.7 belong to this milestone; this section adds what is needed to serve many users at once. The constraints of Section 1 (one computer, no paid cloud resources, no horizontal scaling) stay in force until the milestone is approved.

| Area | What is needed | What today's system does |
|---|---|---|
| **Horizontal scaling and load balancing** | Several backends behind a load balancer, which also ends TLS and asks for the health of each. No backend keeps a state of its own that another one needs | One backend: a lock in the storage directory refuses a second one (Section 10.5). The limits for uploads are counted in its memory |
| **Object storage and direct uploads** | Videos and pictures in object storage, behind the port `VideoFileStorage`. The browser uploads straight to it with a short-lived permission for one key and a largest size, so a large file does not pass through the backend. Playback with signed addresses | Files on the local disk. The backend checks a file while it receives it (Section 10.3). With direct uploads, the same checks must come afterwards, and until then nobody may play or process the file. Cleaning up unused files (Section 10.5) has to be designed again |
| **Quotas and total limits** | For each user: number and size of uploads, storage, minutes of processing, waiting jobs. For the whole system: uploads and decoders at once, storage and money, also if every user stays below their own quota. Who is over a limit gets a clear refusal | Limits for the whole service only: uploads at once, a reserve of free disk space, and slow uploads |
| **Job processing and isolated workers** | Several workers, with leases and fencing (Section 5.6), fair turns between users (P15), and a visible waiting time. A broker only if a trigger of Section 12 occurs. Decoding in an arrangement in which no service that can be reached from outside controls Docker (Section 6.7) | One worker, one video at a time, enforced by a lock on one computer (Section 5.5). The ai-service controls Docker itself |
| **Identity and secure deployment** | Login, ownership of every video and of everything made from it, and a check on every request, also in search and answers. Authentication and encryption between the services and to the database. TLS, secret management, backups that were restored once as a test, monitoring, and a way back to the previous version | No accounts. Every service listens only on this computer |
| **Load tests, efficiency and costs** | See below | Measurements of single videos on one computer (Section 6.7) |

**How it is measured:**

1. *Describe the load first:* how many of the 50 users are active at once, how many minutes of video each one uploads in a day, and how long the videos are. These numbers are assumptions until the beta shows the real ones, and are written down as such.
2. *Fix the targets before the test:* response times, the waiting time for a processed video, and the share of failed requests.
3. *Load test* on the kind of machine that will be used, with real videos that may be used for it: the expected load, several times that load, and many hours without a break. Also what happens when one backend, one worker or the database goes away in the middle.
4. *Efficiency:* processor time, memory, storage, network and, with real models, time on a graphics processor, each **for one minute of video**. Section 6.7 has the first values, without models and for synthetic videos.
5. *Costs:* these amounts, multiplied with the load and the prices of the candidates on that day. The result is a range for each month and each user, with its assumptions, and an upper limit that the quotas enforce.

**Done when:**

- the prerequisites of Section 17.7 are fulfilled and reviewed independently;
- two users with similar videos never see anything of each other, also in search and answers;
- the targets hold for the expected load, and above it the system refuses clearly and recovers by itself;
- the loss of a backend or a worker loses no video and processes none twice with a visible effect;
- the costs of the beta were estimated from measurements and approved by the developer.

**Open** (decision 30): what "50 users" means for the load, the hosting target (decision 19), the login (decision 15), and the order of the steps. No number above 50 is planned; what comes after the beta is decided with its measurements.
