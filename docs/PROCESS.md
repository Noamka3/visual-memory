# Process Log

The project's memory: what was built in each phase, which decisions were made and why, and what went wrong along the way. It complements [ARCHITECTURE.md](ARCHITECTURE.md), which describes the system as it is, and [TESTING.md](TESTING.md), which explains how to run the tests.

**How to maintain it:**
- At the end of every phase, add a section with the same structure: status, scope, timeline, key decisions, incidents and lessons, state at the end, deferred items, next.
- When later work changes something recorded here (a reversed decision, a handled deferred item), add a dated note to the original entry. Do not rewrite history.

## Working agreement

These rules held throughout and still apply. The binding source is [AGENTS.md](../AGENTS.md).

- **Small steps.** Each step is explained in Hebrew before it is implemented and needs explicit approval. Major changes wait for a separate approval.
- **Language.** Code, identifiers and technical documentation are in English.
- **Commits.** The developer commits and pushes manually. Agents prepare changes and propose commit messages.
- **No secrets anywhere.** Secrets never appear in code, logs, tool output or prompts. They live only in the git-ignored `.env`, and agents check them by presence or length only. Error messages never echo configuration values.
- **Tests never touch the development database.** Every database test uses a throwaway Testcontainers instance with random per-run credentials.
- **Development data is preserved.** Agents never modify or delete it, and never change the PostgreSQL admin password. Manual checks against the development database in Phase 0 were read-only, verified with before/after snapshots. Later checks moved to isolated Testcontainers databases.
- **Agents stop only the processes they started**, by PID. Other local services are left alone, such as the Java process on port 8080 and other projects' containers.
- **No new dependency without approval.** Retries, caches and circuit breakers are added only on explicit request.
- **Honest reporting.** Report the actual test results. Never claim a guarantee the code cannot enforce. Verify facts against a source before writing them down.
- **Linux before CI claims.** CI runs on Linux; run the affected suites in an Ubuntu container before claiming that CI will pass (added after incident 6).

---

## Phase 0 — Foundations

**Status:** complete (2026-12-20). The first green CI run on GitHub is [run 50662471724](https://github.com/Noamka3/visual-memory/actions/runs/50662471724): backend 43 s, ai-service 38 s, e2e 40 s.

**Scope.** Phase 0 grew beyond its row in ARCHITECTURE.md §15, which says "Compose with PostgreSQL + pgvector". In addition, it produced:
- runnable skeletons of both services;
- each service's own database access;
- health communication between the services;
- a CI pipeline.

No business logic yet: no video upload, jobs or search.

### Timeline

| Commit | Step | Result |
|--------|------|--------|
| `17a60ce` | Repository setup, infrastructure and backend database integration | `.gitignore`, `AGENTS.md` (with `CLAUDE.md` pointing to it), the approved `ARCHITECTURE.md`, `.env.example` with placeholders. Docker Compose with PostgreSQL 17 + pgvector 0.8.2 on `127.0.0.1:5434`. Schema isolation: `core` (backend, Flyway) and `retrieval` (ai-service, Alembic) under separate least-privilege roles, created by an idempotent bootstrap script (`infra/postgres/bootstrap`). Spring Boot 4.1 backend with JPA and Flyway. |
| `999030f` | ai-service skeleton | FastAPI app factory, `/health`, uv with a locked environment (`uv.lock`). |
| `8b11580` | ai-service database integration | Sync SQLAlchemy 2 + psycopg 3. Alembic for the `retrieval` schema only, never on startup. Liveness/readiness separation. Integration tests on Testcontainers. |
| `14b3a81` | Backend → ai-service health integration | Spring RestClient over a Spring-managed JDK `HttpClient`, with a 2 s connect timeout and a 5 s whole-response deadline. Bounded body reading (64 KiB), and every failure classified as *unavailable* or *invalid*. Actuator groups: `liveness`, `readiness`, `ai-service`. |
| `089bd62` | Bounded ai-service readiness | Each probe uses a direct psycopg connection with a 3 s budget enforced on the socket (`ConnectionDeadline`). At most two probes run at once; further calls fail fast. The pooled engine is created only when needed. Opt-in E2E tests. |
| `b5e6b0a` | CI | GitHub Actions on `ubuntu-24.04`, three jobs: `backend`, `ai-service`, `e2e`. |
| `e5855df` | Linux CI fix | Test helpers fixed for Linux socket semantics (see the incidents below). |

### Key decisions

| Decision | Why | Rejected alternatives |
|----------|-----|-----------------------|
| One PostgreSQL instance, two schemas, one role per service | Strict ownership without operating two databases | Shared schema; a database per service (too heavy for now) |
| Host port `5434`, bound to `127.0.0.1` | The planned `5433` was already used by another local project's PostgreSQL container. The loopback bind keeps the database unreachable from the network. | `5433` (conflict); binding on all interfaces |
| Spring **RestClient**, synchronous | Simple, and enough for the health checks and job calls planned | WebClient (would add WebFlux/Reactor for no need); HTTP Interface `@HttpExchange` (handling "`503` is a valid answer" is less clear; possible later) |
| The read timeout is a deadline for the whole response | A trickling or stalled body must not hold a request beyond 5 s. Verified with real sockets. | A per-read socket timeout (lets a trickling body run indefinitely) |
| Classify failures by phase (transport vs parsing) | The same Java exception type can mean either. Classifying by exception type misclassified a stalled body and a UTF-32 body. | Classification by exception type |
| Liveness never depends on PostgreSQL or the ai-service | A dependency outage must not get the backend restarted | — |
| Root `/actuator/health` is `DOWN` while the ai-service is down | Accepted explicitly: it is a diagnostic view, and probes use the groups | Hiding the ai-service from the root view |
| Readiness: a **synchronous** direct psycopg connection per probe, plus a socket shutdown at the deadline | The only option shown in experiments to release a thread blocked on a half-open connection | psycopg `AsyncConnection` (a 1 s deadline returned after about 11 s, because cancellation waits for the server); `statement_timeout` alone (needs a reachable server); TCP keepalives (minutes); a coroutine timeout (leaves the thread blocked) |
| Readiness concurrency limit of 2, non-blocking | Fail fast with `503` instead of piling up threads and connections | A blocking semaphore; an unbounded number of probes |
| `DB_HOST` default `127.0.0.1`, configurable | `localhost` may resolve to several addresses, and each one costs a full connect timeout. Containers set the service name. | `localhost` |
| E2E tests live under `ai-service/tests/e2e/`, opt-in (`-m e2e`) | They reuse the Testcontainers setup, the database bootstrap and the stalling proxy, and need no new top-level folder | A new top-level `e2e/` folder |
| One CI workflow, three jobs, actions pinned by full SHA | Least privilege (`contents: read`), no secrets, reproducible actions. E2E checks the SHA-256 of the jar built in the same run. | Floating action tags; rebuilding the jar in the e2e job |

### Incidents and lessons

1. **Secrets printed during agent work (early in the phase).**
   - The values were rotated.
   - Lesson: check secrets by presence or length only, never print them (AGENTS.md, Security).
2. **Passwords in pytest output.**
   - Cause: a dataclass `repr` printed the test passwords.
   - Fix: `field(repr=False)`.
   - Lesson: anything that may appear in a traceback must not contain secrets. Leak checks use `leaked_secrets(...) == []` instead of `secret not in text`, because a failing `in` assertion prints the secret.
3. **`model_copy` skips validation.** `Settings.model_copy(update=...)` left a password as a plain `str` instead of `SecretStr`. Tests build settings through validation instead.
4. **Misclassified HTTP failures (Java).**
   - A stalled body was reported as *invalid* because the I/O error arrived wrapped in a `RestClientException`.
   - A UTF-32 body was reported as *unavailable* because the decoding error is an `IOException`.
   - Fix: read the body (bounded) first and parse it second, and classify by phase.
5. **Async psycopg was not a simpler deadline.** Measured, not assumed: cancellation during a query waited for the server (about 11 s against a 1 s deadline). This decided the synchronous `ConnectionDeadline` design.
6. **CI failed on Linux, although everything passed on macOS.** Both causes were reproduced in an Ubuntu 24.04 container.
   - **The 15-minute hang:** on Linux, `close()` does not wake a thread blocked in `recv()` on the same socket, so the test proxy's teardown waited forever. On macOS it does wake it.
   - **The failing test:** writing to a socket whose peer was shut down raises `BrokenPipeError` on Linux, while macOS accepts it silently.
   - **Fix:** `shutdown()` before `close()` in the test proxy (production code already did this), and the proxy fails fast if a thread does not stop.
   - **Diagnostics:** `faulthandler_timeout` now dumps every thread's stack if a test hangs.
   - **Lesson:** run the suite on Linux before trusting macOS results. The command is in TESTING.md.
7. **Shell quoting in zsh.** In `-v "$R:$R:ro"`, zsh reads `:r` as a modifier of `$R`. Always write `${VAR}` before a colon.
8. **A flaky thread-count assertion.** It counted the stalling proxy's own threads. It now checks that no `threading.Timer` is left alive, which is what the test means to verify.

### State at the end of Phase 0

| Suite | Result |
|-------|--------|
| Backend (`./mvnw verify`) | 104 tests, 0 failures, 1 skipped (the opt-in network test, `-Dtests.network=true`) |
| ai-service (`pytest -m "not e2e"`) | 77 passed |
| E2E (`pytest -m e2e`) | 3 passed |
| CI on GitHub | all three jobs green |

Documentation at the end of the phase:
- [README.md](../README.md): repository layout, local commands, CI structure;
- [ARCHITECTURE.md](ARCHITECTURE.md): §11.3 (HTTP client), §11.4 (readiness budget), §14.2 (health groups) and §16 (decisions);
- [TESTING.md](TESTING.md): all suites, E2E, running on Linux, keeping credentials out of reports;
- this log.

### Deferred items and known risks

Each is deferred by decision and documented where it belongs.

| Item | Where documented | Handle when |
|------|------------------|-------------|
| **L1** — a `WARN` on every failed ai-service probe floods the log while the service is down; log only UP↔DOWN transitions | only here | Before running health checks at a high frequency |
| **L2** — every health call reaches the ai-service, with no short-TTL cache | only here | If health traffic grows |
| **L6** — Actuator runs on the application port and shows component names (`show-components=always`) | only here | Before the public API is exposed |
| **M4** — the pooled application engine has no client-side query deadline | ARCHITECTURE §11.4 | With the first ai-service repository |
| Connect time grows per resolved address; DNS resolution is bounded only by the OS resolver | ARCHITECTURE §11.4 | Accepted. `DB_HOST` defaults to one address. |
| Orphan PostgreSQL backends after a network partition | ARCHITECTURE §11.4 | Server keepalive / `client_connection_check_interval` settings, with approval |
| The uv version is pinned only in the workflow (`UV_VERSION`) | README | Update it when upgrading uv locally |
| No branch protection yet | README (**2026-12-23, correction:** the README never mentioned it; this log is the only record) | Configure required status checks on GitHub (manual) |
| Action SHAs are updated manually (no Dependabot) | README (**2026-12-23, correction:** the README says only that actions are pinned by SHA; the manual updates are recorded only here) | Periodically, or by adding Dependabot with approval. **2026-12-30: handled**, see "Updates of dependencies" in Phase 2 |
| Default database host differs: backend `localhost`, ai-service `127.0.0.1` | ARCHITECTURE §13.1 | When the backend gets the same multi-address concern, or when the services are containerized |
| The services are not containerized yet (no Dockerfiles). In containers, `DB_HOST`, `DB_PORT` and `AI_SERVICE_BASE_URL` must be set. | ARCHITECTURE §13.1 | When the services move into Compose |
| No linter, formatter or type checker chosen yet (Python and Java) | ARCHITECTURE §16, item 10 | Before the codebase grows; then add them to CI |
| ARCHITECTURE §15 still describes Phase 0 as "Compose with PostgreSQL + pgvector" only | — | Update the row to match the actual scope, with approval. **2026-12-22: handled.** A status note was added under the table; the row and its approved scope were left unchanged, as decided. |

### Next

**Phase 1** (ARCHITECTURE §15):
- backend video upload and catalog, with file storage in the `core` schema;
- the ingestion job, committed as `PENDING` together with the video;
- a content endpoint with HTTP Range support, so a video can be played and seeked in the browser.

## Phase 1 — Video upload, catalog, playback and web frontend

**Status:** complete (2026-12-26). The last step is in `23220d2`, green in [run 51954645730](https://github.com/Noamka3/visual-memory/actions/runs/51954645730).

### Summary

**Scope.** The row in ARCHITECTURE.md §15 asks for upload, a list and playback with seeking, and for the ingestion job to be saved with the video. That was done in steps 1.1 to 1.10. Three steps were added on 2026-12-26, with approval: the web frontend (1.11), courses and folders (1.12), and deleting, renaming and searching by title (1.13).

**What a user can do now:** upload an MP4 or WebM video, watch it and jump to any point, arrange videos in courses and folders, and rename, move, find and delete them, in a dark or a light theme. **Not yet:** nothing looks inside a video. Its job waits as `PENDING` until Phase 2, and the screens for summaries, questions and exams say that they are empty.

**The decisions that shaped the phase** (the details are in the steps below):

| Decision | Why |
|----------|-----|
| The file is stored first, then the video and its job in one transaction | A failure can leave an unused file, but never a video without a file or without a job |
| When a video is deleted, the rows go first and the file last | The same rule, seen from the other side |
| Our own `Range` handling, not Spring's | A probe showed that Spring's behaviour did not meet the requirement (step 1.9) |
| Two levels of folders, checked by the application | Enough for "course, then lectures", and simple to use and to explain |
| The browser reads the picture and the length from the video | The backend stays without a decoder for untrusted files. Phase 2 moves this to the ai-service (ARCHITECTURE 11.9) |
| Browser tests for two whole scenarios only | They find what tests of one part cannot, such as a wrong address; the details are cheaper to test in the parts |

**State at the end:**

| Suite | Result in CI |
|-------|--------------|
| Backend | 1507 tests, 0 failures, 1 skipped (the opt-in network test) |
| ai-service, without end-to-end | 141 passed |
| Frontend | 107 passed; types, lint and build clean |
| End-to-end, two of them in a browser | 15 passed |

**Deferred items and known risks:**

| Item | Handle when |
|------|-------------|
| No accounts or access control: whoever reaches the API sees and changes everything | Before the system leaves one computer (ARCHITECTURE 17.7) |
| Sorting the library is shown, but disabled | When it is asked for |
| The interface knows the upload limit only from the server's refusal | With an endpoint for the limit, a backend change of its own |
| The JavaScript is one file of about 580 KB | Before the site is served over the internet |
| The browser tests play WebM only, in Chromium only | When another browser matters |
| The deferred items of Phase 0 that are not marked as handled | As written there |

**Next: Phase 2** (ARCHITECTURE §15): the ai-service accepts jobs and works through them, first with stand-ins for the real models, and the backend sends the jobs and follows their progress. The thumbnail and the duration come with it (ARCHITECTURE 11.9). It starts with a plan that needs approval.

### Steps

| Step | Status |
|------|--------|
| [1.1 Flyway migrations](#11-flyway-migrations) | done (`12676e5`) |
| [1.2 Domain model](#12-domain-model) | done (`4a6f684`) |
| [1.3 JPA persistence](#13-jpa-persistence) | done (`c7d3bd2`) |
| [1.4 Local video file storage](#14-local-video-file-storage) | done (`569f29a`) |
| [1.5 Upload validation](#15-upload-validation) | done (`b5bf744`) |
| [1.6 Upload video service](#16-upload-video-service) | done (`b1ce9c8`) |
| [1.7 Upload API](#17-upload-api) | done (`4436a6b`) |
| [1.8 Catalog API](#18-catalog-api) | done (`614e256`) |
| [1.9 Content API](#19-content-api) | done (`52f078e`) |
| [1.10 Verification and closure](#110-verification-and-closure) | done (`434214a` to `280cdc2`, 23 commits) |
| [1.11 Web frontend](#111-web-frontend) | implemented |
| [1.12 Courses and folders](#112-courses-and-folders) | implemented |
| [1.13 Deleting and searching](#113-deleting-and-searching) | implemented |

#### 1.1 Flyway migrations

`V1__create_videos.sql`, `V2__create_ingestion_jobs.sql`: NOT NULL, named CHECK/UNIQUE/FK constraints, two job indexes, `REVOKE ALL FROM PUBLIC`. `CoreSchemaMigrationTest` (58 tests) covers every constraint, the indexes and the privileges of both roles. Backend suite: 162 tests, 1 skipped, on macOS and in Ubuntu 24.04.

#### 1.2 Domain model

`video.domain`: `Video`, `VideoId`, `VideoTitle`, `StorageKey`, `VideoFormat`, `VideoStatus`, `VideoRepository`. `ingestion.domain`: `IngestionJob`, `JobId`, `JobStatus`, `IngestionJobRepository`. Immutable records, no framework imports (guarded by `DomainIndependenceTest`), transition tables from ARCHITECTURE §5.2. `DomainSchemaAlignmentTest` checks the domain against the schema in both directions. A review round (own re-read plus an independent reviewer) led to fixes: storage key tied to the video id, visible-character title rule, `submittedAt` rule for submitted jobs, stricter alignment and independence tests, dead `isFinal`/`matches` removed, repository paging contract. A second independent review led to: valid-Unicode rules for `title` and `last_error` (NUL rejected by PostgreSQL, unpaired surrogates silently turned into `?` by the driver, both verified), enum-mapping cases moved out of the alignment test, missing alignment cases added.

#### 1.3 JPA persistence

`VideoJpaEntity`/`IngestionJobJpaEntity` (enums as text), `VideoMapper`/`IngestionJobMapper` (microsecond truncation, unknown stored values are data errors), `JpaVideoRepository`/`JpaIngestionJobRepository` on `EntityManager.persist` + `flush`, `REQUIRED` transactions. Tests: mapper unit tests; Testcontainers tests for round trip, duplicate ids (no overwrite), paging order with ties, latest job, FK, video + job in one transaction, errors raised before commit, schema validation. An independent review led to: `nullable = false` on NOT NULL columns, `getResultList` instead of unclosed result streams, documented rollback-only and read-only behaviour (both tested), plain-SQL checks of stored values in UTC, a 2000-code-point `last_error` round trip, cleanup after each test, and one weak test removed. Before closing: a page-size cap (`VideoRepository.MAX_PAGE_SIZE` = 100) with boundary tests. Backend suite: 353 tests, 1 skipped, on macOS and in Ubuntu 24.04.

#### 1.4 Local video file storage

`VideoFileStorage` port in `video.application` (it returns Spring's `Resource`, for Range support later), `LocalVideoFileStorage` + `VideoStorageProperties` (`VIDEO_STORAGE_DIR`). Streaming through a fixed buffer, size limit reading at most one byte past it, fsync, publish by hard link (no overwrite, no visible partial file), cleanup of only its own temporary file, startup checks (no symbolic-link subdirectories, a real cross-directory hard link). Spring tests get a fresh temporary storage directory via `src/test/resources/config/application.properties` (guarded by a test); the E2E backend gets one via `VIDEO_STORAGE_DIR`. An independent review led to: `VideoContentReadException` for a failing input stream, exact limits in the Javadoc (a leftover hard link keeps a deleted video's data; fsync wording), tests for "removes only its own temporary file" and a failing link. Deliberate-defect check: 13 defects, 12 caught by failing tests; the one left (probe linking inside one directory) cannot be detected on a single filesystem. A loosened size check made the suite hang, so the storage tests now have a time limit. Backend suite: 403 tests, 1 skipped on macOS, 3 skipped in Ubuntu 24.04 (the two permission tests are skipped as root); E2E: 4 passed.

#### 1.5 Upload validation

`VideoUploadValidator`, `VideoFormatDetector` (`Mp4Signature`, `WebmSignature`), `ValidatedVideoUpload`, `VideoUploadRejectedException` in `video.application`; `VideoUploadProperties` + `VideoUploadConfiguration` (`VIDEO_MAX_UPLOAD_SIZE`, multipart limits derived from it). Strict declared/detected type match and an MP4 major-brand allow-list, documented as MVP policy (ARCHITECTURE 10.3). Header fixtures are the first bytes of real ffmpeg files. Tests: valid headers, fakes, every truncation, single-byte corruption and random mutation of valid headers, partial reads, reading to EOF, stream ownership, read errors, the validator's output stored by the real storage. Deliberate-defect check: 17 defects, 14 caught at first; two survivors showed tests that rejected input for a different reason (a child ID longer than 4 bytes, a well-formed non-header first element) and got targeted tests; the third (reading the box size as signed) is equivalent, since every such size is beyond the prefix. An independent review (no critical or high findings) led to: exact Javadoc on the multipart auto-configuration, trimming only space and tab in the declared type, a `toString` without the title, an honest name for the size test, tests for an empty `VIDEO_MAX_UPLOAD_SIZE`, a slow short stream and corrupted type, brand and DocType bytes. Backend suite: 552 tests, 1 skipped on macOS, 3 skipped in Ubuntu 24.04.

- **Step 1.6 must** pass `VIDEO_MAX_UPLOAD_SIZE` to `VideoFileStorage.store` (the validator does not check size).
- **Step 1.7 must** test the multipart limits over real HTTP: a large request, a large text field, and cleanup of the container's temporary files.

#### 1.6 Upload video service

`UploadVideoService` (application layer, plain Java), `UploadedVideo`, `VideoUploadOutcomeUnknownException`; `UploadVideoServiceConfiguration` (passes `VIDEO_MAX_UPLOAD_SIZE` to `store`); `TimeConfiguration` (UTC `Clock` ticking in microseconds). Flow and failure table in ARCHITECTURE 10.4: validate and store with no transaction or connection, then both rows in one new transaction with explicit `getTransaction`/`commit`/`rollback` (chosen over `TransactionTemplate`, with approval, so a failure before COMMIT can be told from one during commit). Guards: no outer transaction (checked before reading input, and `isNewTransaction` after begin), rollback-only checked before commit (Spring 7.0.12's commit of a locally marked status rolls back without throwing, checked in the bytecode). The file is deleted only when this upload stored it and nothing can be committed: before begin, or after a successful rollback. Any failure once commit is called, `UnexpectedRollbackException` included, is an unknown outcome: the file is kept. Tests: Testcontainers integration tests that wrap one real collaborator per test (failing inserts, commit that commits then throws, local and global rollback-only, failing rollback and delete, clock failure, existing file, no transaction or Hikari connection during the write, call inside a transaction, eight concurrent uploads, exact size and bytes), the real Spring bean, unit tests for a joined status and `Error`s, a wiring test for the limit. An independent review (no critical or high findings) led to: compensation helpers that also catch `Error`, a log entry for an `Error` from commit, stricter assertions in the local rollback-only test. Own re-read: a failed rollback no longer counts as proof that nothing was committed (the file is now kept). Deliberate-defect check: 22 defects, all caught; removing the commit first made the suite hang (pool exhausted), so the test class now has a 2-second connection timeout. Backend suite: 587 tests, 1 skipped on macOS, 3 skipped in Ubuntu 24.04.

#### 1.7 Upload API

`POST /api/v1/videos` (`VideoUploadController`, `UploadRequestParts`, `UploadVideoResponse`, `VideoApiExceptionHandler` in `video.api`; `ApiProblem`, `GlobalExceptionHandler`, `MultipartFailures`, `ServerErrorLog`, `ProblemErrorController` in `shared.api`). `201 Created` + `Location` (changed from the planned `202`, with approval; the `Location` URL is `404` until step 1.8). Strict request shape from `getParts()`: exactly one `title` field and one `file` part, no query or path parameters. Every error handled by the application is an RFC 9457 problem with a stable `code`, a fixed text and `instance` = route template or `about:blank`; mapping table in ARCHITECTURE 11.5. Multipart failures are the client's only on evidence (no usable boundary; Tomcat's `MalformedStreamException` or `BadRequestException` in the cause chain), never by message; an unwritable temporary directory is `500 UPLOAD_FAILED`. 5xx logs carry the code, route template and exception class names (at most 5). Spring Boot's `/error` page (JSON with the path) is replaced by a problem. Tests: MockMvc (shape, response, stream handling, every failure, no marker in body or log), real HTTP through embedded Tomcat (each size limit alone with a control, part count and header limits, malformed bodies, invalid chunked encoding, client disconnect, unwritable temporary directory on both failure paths, no leftover rows, files or Tomcat temporary files), unit tests for the classification, the log and the error page, and an E2E upload to the packaged jar. Two independent reviews: the first found one high issue (a client disconnect or bad chunked body reached the controller as a raw `IOException`, was logged as `INTERNAL_ERROR` and answered by Boot's `/error` with the path; the test that should have caught it asserted nothing), fixed with the classification in the controller and the problem error page; the second found no critical or high issues, and its medium and low findings were fixed or documented. Deliberate-defect check: 50 defects, all caught (the earlier rounds found the untested server-side multipart branch, the untested log depth, and an empty quoted boundary misreported as a server error). Backend suite: 660 tests, 1 skipped on macOS; 5 skipped in Ubuntu 24.04 as root (the two temporary-directory tests need a non-root user and pass in Ubuntu as uid 1000). E2E 6/6 on macOS and Linux. Manual smoke test (2026-12-22, by the developer with Postman): the packaged jar ran against a throwaway PostgreSQL container with random credentials and a temporary storage directory, never the development database or storage. A real 571,346,576-byte WebM was answered `201` in 2.37 s; the video row (`UPLOADED`, `video/webm`, exact size) and its job row (`PENDING`, 0 attempts, same commit timestamp) were correct; the stored file's size and SHA-256 matched the original; `.incoming` and Tomcat's temporary directory were empty. 14 invalid requests (missing, extra and duplicate parts, blank and over-long titles, wrong, mismatched and unrecognized types, an empty file, a query parameter, a JSON body, `GET`, an unknown path) each got the expected status and `code` and stored nothing. The log had no error, exception or credential. Not checked by hand: a file over the size limit. Not done (open): `X-Request-ID`, authentication and rate limiting (the API must stay on a trusted network).

#### 1.8 Catalog API

`GET /api/v1/videos` and `GET /api/v1/videos/{id}` (ARCHITECTURE 11.6). `VideoCatalogService`, `VideoPageRequest`, `VideoPage`, `VideoDetails`, `VideoNotFoundException` in `video.application`; `VideoCatalogController`, `VideoCatalogParameters`, `VideoCatalogExceptionHandler`, `VideoRoutes` and four response records in `video.api`; `DatabaseFailures` in `shared.api`; `VideoCatalogConfiguration`. `VideoUploadController` now takes its route and `Location` from `VideoRoutes` (no behaviour change). Approved decisions: offset pagination (default 20, max 100, offset at most 10,000), unknown parameters rejected, relative `playbackUrl` returned now (it answers `404` until 1.9), `durationMs: null` present, no index and no migration. One read-only `REPEATABLE READ` transaction per call, checked on PostgreSQL. Deviations from the plan: one `VideoCatalogParameters` class instead of two; a corrupted stored row is `500 DATABASE_FAILED`, not `INTERNAL_ERROR`, because the repository translates the mapper's exception. Tests after the final review points below: backend 1012 (1 skipped) on macOS and in Ubuntu 24.04 as a normal user; ai-service 77; E2E 9 (3 new) on both; the credential scan of the test reports is clean. (Earlier in the step: 976 before the independent review's fixes, also as root with 5 skipped; 980 after them.) Independent review: no critical or high finding; test gaps fixed (a HEAD test that could not fail, an `Error` from a query, a transaction that cannot start, an over-exact SQLSTATE assertion). Final review points from the developer, done before the commit: (1) Hibernate's error log, which printed database messages with row values, is switched off with `hibernate.jdbc.log.errors=false` only, and `ServerErrorLog` now prints the SQLSTATE; (2) a percent-encoded id is accepted when it decodes to a canonical UUID, with tests for double encoding, encoded separators, malformed encodings and path parameters, and no URL parsing of our own; (3) a transaction that cannot start is `503` only with a connectivity cause, otherwise `500`; (4) the upload endpoint now uses the same `DatabaseFailures` classification, which changes two of its answers (ARCHITECTURE 11.6). Deliberate defects, **not a complete round**: 76 are prepared in the script; 57 were run in three rounds (transaction and service rules; security, error mapping, paging limits and input rules; then the classification, logging and UUID rules after the final fixes) and all are caught, one of them (offset limit 10,001 accepted) only after a test for 137 × 73 was added; one more was run and caught before the code it changed was rewritten.

- **19 were not run:** `offset_limit_exclusive`, `page_guard_removed`, `default_size_changed`, `total_pages_plus_one`, `ten_digits`, `signed_numbers`, `unicode_digits`, `empty_value_is_default`, `split_drops_trailing`, `not_found_as_200_null`, `client_error_logged_with_query`, `handler_unscoped_order_low`, `dbf_unbounded` (it would loop forever on the cause-cycle test), `playback_absolute_from_host`, `playback_missing`, `created_at_local`, `duration_zero_for_null`, `page_and_size_swapped`, `produces_removed_list`. Tests exist for most of these rules, but whether they would catch the defect is unproven. Still logged, by the connection pool and not by Hibernate: the driver's message for a broken connection (ARCHITECTURE 11.6).
- **Manual smoke test (2026-12-22, by the developer in Postman):** an isolated environment (a throwaway PostgreSQL container with in-memory data on port 5440, a temporary storage directory, the packaged jar on `127.0.0.1:8091`); upload, list, details, pagination and the negative requests all answered as expected. Checked afterwards, read-only: 2 videos and 2 `PENDING` jobs (no attempts, no error), one job per video; 2 stored files whose SHA-256 equals the original 571,346,576-byte WebM (`3282…aef2ff`), each storage key matching its video id; nothing in `.incoming` and nothing in Tomcat's temporary directory, so the rejected requests left no row and no file; the backend log (54 lines) had no `ERROR`, no stack trace, no SQL, no title, no storage key and none of the three passwords, and its only `WARN` was the pool's clock-leap notice. Which negative requests were sent was not recorded by the server (there is no access log); that they were answered correctly is the developer's observation. The environment was then stopped (the backend by PID, the container removed) and its directory deleted.

#### 1.9 Content API

`GET` and `HEAD /api/v1/videos/{id}/content` with HTTP Range (ARCHITECTURE 11.7). `VideoContentService`, `VideoContent`, `VideoContentUnavailableException`, `SnapshotRead` (the catalog's explicit transaction handling, extracted and shared) in `video.application`; `VideoContentController`, `RequestedRange`, `StoredBytes`, `StoredFileReadException`, `RangeNotSatisfiableException` in `video.api`; `AbortedResponseFilter` in `shared.api`; `VideoContentConfiguration`. Changed: `VideoCatalogExceptionHandler` (content errors, failures while sending), `GlobalExceptionHandler` and `ProblemErrorController` (write nothing into a response that has started), `JpaVideoRepository.findById` (a query instead of `EntityManager.find`), `VideoCatalogService` (uses `SnapshotRead`). No new dependency, no migration.

- **Approved decisions:** several ranges → whole file; malformed `Range` → `400`; file missing or of another size → `500 VIDEO_CONTENT_UNAVAILABLE`; no `ETag`/`Last-Modified`, and any `If-Range` → whole file; `nosniff`.
- **Changed after the plan, for RFC 9110, on the reviewer's findings:** empty list elements are skipped instead of refused (section 5.6.1.2); `Range` is read only after the video was found, so an unknown id with a malformed `Range` is `404` (section 14.2).
- **Checks:** backend 1320 tests, 0 failures, 1 skipped, on macOS and in Ubuntu 24.04 as uid 1000; ai-service 77 passed and E2E 11 passed on macOS and Linux, including a 384 MB video through a JVM with a 96 MB heap; credential scan of the Linux reports clean. Independent review: 1 high, 3 medium, 6 low findings, all addressed except the name of `InvalidCatalogRequestException`, kept to limit the change. Deliberate defects: 22 of 22 caught (21 by the Java tests, 1 by the small-heap E2E test); the unmutated baseline passed first.
- **Not verified:** manual Postman and browser tests were skipped by the user's decision, so playback and seeking in a real browser have not been observed; an isolated environment was prepared for them, checked with `curl` only (`200`, `206`, `416`, `400`, `HEAD`, full body identical to the uploaded file) and removed. Playback and seeking were later observed in an automated browser (step 1.10).

#### 1.10 Verification and closure

A verification step: no new feature, dependency or migration. A read-only review of all Phase 1 code, tests and documents came first and gave a 12-item plan, approved with refinements.

- **Production changes, three and small:** `JpaVideoRepository.findById` reads a list instead of a result stream (in Hibernate 7.4 `getResultStream()` opens a scroll whose statement stays open until the transaction ends); two warnings of `LocalVideoFileStorage` passed the exception object, whose message holds the full path, and now log the exception class (for a leftover temporary file also its random file name); a Javadoc of `VideoDetailsResponse` still said the playback address answers `404`.
- **Tests added:** after every test of `UploadVideoServiceIntegrationTest` the pool has no borrowed connection; the `Accept` header does not change the content endpoint's answers (six values; `200`, `206`, `HEAD`, and the `404`, `416`, `400` problems); the leftover-temporary-file warning names the file and never its directory; an end-to-end lifecycle scenario on a database and a storage directory of its own (`test_backend_video_lifecycle_e2e.py`), for which the body of the integration fixture became the context manager `started_database()`.
- **Browser check:** Chrome, driven by an automation tool that is not a project dependency, played and seeked a 90-second WebM and a 90-second MP4 served by the packaged jar from a throwaway database; what was observed and what was not is in TESTING.md ("Browser playback check").
- **The context-start failure seen once on Ubuntu in step 1.9 was not reproduced:** 30 container starts in the same image, as the same user, each followed at once by a connection, gave 0 failures. No workaround was added and the cause is still unknown.
- **Kept and documented:** the `416` text describes one of its two causes; the contract is unchanged (ARCHITECTURE 11.7).
- **Documentation:** ARCHITECTURE got dated status notes where the design and the built system differ (3.3, 11.1, 11.3, 13, 14, 15) and corrections in 8.1, 10.2 and 11.7; TESTING describes the new tests and the browser check; PRODUCT records how playback was checked.
- **Checks on the final code:** backend 1327 tests, 0 failures, 1 skipped, on macOS and in Ubuntu 24.04 as uid 1000 (1320 before the step, on the unchanged commit, on both); ai-service 77 passed and E2E 12 passed on macOS and in Ubuntu 24.04; the credential scan of the reports and logs is clean (of the Ubuntu backend run only the console output was kept and scanned).
- **Deliberate defects:** the unmutated copy passed first; 22 of 22 were caught by the Java suite, and the 11 of them that were also run against the lifecycle test were caught by it too. A 23rd, written to survive, did: `findById` through an unclosed stream returns the same results, so that correction is not pinned by a test, and neither is the changed probe-file warning. That round ran before the review's fixes. After them, three defects were run again on narrow test sets to read the failure messages (the pool assertions and the new log test are what failed), and one new defect (the warning logs the whole path) was caught; the narrow sets passed unmutated first.
- **Independent review:** no critical or high finding. One medium finding, that a failing leak assertion prints the secrets, was tested in real pytest runs and not reproduced, so the existing assertions are unchanged. Five low findings were fixed: assertions that depended on the log format, a session check and a log check with no positive control, a warning that no longer said which file was left, a hard-coded migration list, a comment that claimed too much. A second review, of the final change set and again without the author's conclusions, also had no critical or high finding. Its one medium finding was confirmed by measurement and fixed: on CI a failed comparison of two large, different byte strings is explained by a diff that would outlast the job's time limit, so the lifecycle test now compares lengths and SHA-256 digests (a deliberate one-byte shift of a range body is caught in 4 seconds with `CI` set). Three inaccurate sentences in the new ARCHITECTURE notes were corrected. On the developer's approval the same change was then made in two older end-to-end modules, for four comparisons: a 3 MB body assembled from ranges, a 1 MB range, a 5 KB file and an 8 KB stored file (the 3 MB one no longer keeps the assembled body in memory). The report that proposed it had listed four places with one mistake: it counted a 1,000-byte comparison, which stays direct because its diff takes 0.07 s, and missed the 1 MB one. Faults added on the test side (one byte flipped, the last byte dropped, the bytes replaced) made each of the four fail at its own line within two seconds with `CI` set.
- **Request identifier and JSON logs** (approved on 2026-12-22 as a separate part of this step, after its design; ARCHITECTURE 11.3 and 14.2): `RequestIdFilter` in `shared.api` gives every request a new random UUID, in the `X-Request-ID` response header and in the logging context as `http.request.id`; a client's `X-Request-ID` is ignored; the error-page dispatch reuses the identifier. Every `response.reset()` in Spring MVC, Spring Boot and Tomcat was inspected before choosing how to keep the header: the only one in the request path is the application's own (a stored file that cannot be read), so that handler puts the header back and no response wrapper was added. The backend logs ECS JSON through Spring Boot's own structured logging (`logging.structured.format.console=ecs`); no dependency was added, and the ai-service is unchanged. No line is logged per request: the identifier is attached to what is already logged. The storage's startup line with the absolute directory is kept as a documented local-development exception. `HttpAiServiceClient`'s warning was left as it is: the report that proposed changing it said its exception messages contain the ai-service's address, which is wrong (they are built from fixed text, the status and class names), and a test now asserts that the host name is absent.
  - **Tests:** a JUnit extension (`ApplicationLogging`) sets logging up from `application.properties` before the first test class, so tests without a Spring context log JSON too; `LogEvents` reads the captured output as parsed events; the log assertions of 12 test classes now check presence on parsed fields, severity on `log.level` and absence on the raw text plus every decoded value; `RequestIdFilterTest` (16 tests) and `RequestIdHttpTest` (26) are new. In Python the same helpers serve the end-to-end tests: the jar's whole log must consist of JSON events, and the ai-service client's warning must be logged under the identifier of its response.
  - **Deliberate defects (a round of its own):** the unmutated test set passed first, and 10 of 10 were caught, each for the reason it was written for: the identifier left in the logging context, removed only on success, the header not put back after the reset, a client's identifier trusted, the error dispatch not filtered, a new identifier in the error dispatch, another logging-context key, one identifier for all requests, JSON logging switched off, the test logging extension switched off. A first attempt of the round is not counted: its unmutated run failed, which uncovered an order dependence dating from step 1.9 (see the lessons). One defect of the counted round was caught only by the HTTP test; the unit test was then made to imitate Tomcat's error dispatch faithfully and caught it in a separate run.
  - **Independent review**, without the author's conclusions: no critical, high or medium finding. Three low findings were confirmed and fixed: two sentences claimed that every log line of a request carries the identifier, while Tomcat's own report of an exception that escaped the application does not (seen in a test run); two severity checks no longer looked at lines that are not JSON; and log lines were split at U+2028, which the JSON writer leaves unescaped, so an event could vanish from the parse (shown with a probe before and after the fix). Two notes were acted on: Spring Boot's character-encoding filter shares the filter's precedence, and the lifecycle check accepted any JSON object.
  - **Checks on the final code:** backend 1369 tests, 0 failures, 1 skipped, on macOS and in Ubuntu 24.04 as uid 1000; ai-service 77 passed and E2E 12 passed on macOS and in Ubuntu 24.04 with `CI` set; the credential scan of the reports and logs of these runs is clean; the development database (read-only check: no videos, no jobs, two migrations) and `data/` are unchanged.
- **Code quality and readability review** (the developer's condition for publishing; approved on 2026-12-23, done on 2026-12-23 and 2026-12-24). Five readers and the Lead read all 227 files of the repository that are not generated or data: 82 findings (8 high, 16 medium, 58 low) and eight possible defects. An independent check of 15 files judged "no change needed" found seven misses, so the review was widened, with a deliberate defect for every rule a reader could name: 54 confirmed rows (4 high, 26 medium, 24 low). Each change went into a stage of its own, saved outside the repository, so that readability work, fixes, hardening and documents stay apart:
  - **Documents and comments** (D1): sentences that said more than the code does.
  - **Tests** (D2): the five tests that had missed a deliberate defect; every problem helper checks `detail` and `instance`, with the 24 fixed texts written out; role attributes, domain sub-packages, body limits and multipart depth; the widened review's rows.
  - **Security and harness fixes:** a rejected ai-service configuration no longer prints input values, and every path that could print one was measured (E5); the end-to-end harness checks that its storage and database are throwaway before any request, and searches a log for the run's passwords before redacting it (E6); `db-bootstrap.sh` reads `.env` as data instead of executing it, and the credential scan has tests (E7).
  - **Readability** (D3 tests, D4 production code, D5 infrastructure, D6 the Phase 1 part of this file): no assertion weakened and no API behavior changed. Two classes were renamed (`VideoUploadExceptionHandler`, `VideoUploadReadException`), and one small helper (`CauseChain`) replaced four bounded walks over an exception's causes.
  - **Separate fixes:** titles and remote error text no longer appear in `toString()` (E1); `StoredBytes.skip` ignores a negative count and wraps read errors (E3); Spring's warning for a `405`, which quoted the request's method, is no longer written (E4).
  - **Rules and documents:** the AGENTS.md rule on errors and logs made precise (F1); the reason for the minimum connect timeout of 2 s corrected (G1).
  - **Final review** (G2 to G5): an independent review of the complete diff raised seven points; six were confirmed and fixed, one was rejected with its reason. A clean-up error of a test database that cannot start no longer carries the library's error, which quotes the administrator password; the tests that read a running backend's log search it for the run's secrets first, or show only `True` or `False` when they fail; a unit test that needed the Docker daemon is marked `integration` (G2). The reset test of the request identifier compares the identifier itself (G3). Two readability points in the bootstrap script's tests (G4). A class comment, and TESTING.md's unit-only command, which also selected the end-to-end tests (G5). The closing checks found the same order in a readiness integration test: it compared the logged warnings before it searched them for the run's passwords, so a password logged by mistake would have reached the test report that CI uploads. The search now comes first, and TESTING.md says what pytest's console still shows (G6).
  - **Not changed:** the Maven Wrapper checksum waits for the developer's decision, because one checksum cannot fit both archives the wrapper may download and the documented Linux images have no `unzip` (E2); a factory method for two tests (R4-20) is the developer's call; one raw HTTP test client, invisible characters in titles and speculative changes for possibly flaky tests stay deferred; `checkLiveness()` stays until Phase 2 is planned; the two dormant last-resort error paths are documented in ARCHITECTURE 11.7.
  - **Checks on the final code:** all suites pass on macOS and in Ubuntu 24.04 containers: the backend's 1404 tests with 0 failures and 1 skipped (the opt-in network test), the ai-service's 141 (in the container 140 and one skipped, because root can read every file), and the 13 end-to-end tests. On the code before the final review's fixes, the review's 166 deliberate defects ran again: 158 were caught for their own reason, five survived as expected (each recorded as not covered, or as checked by reading), and three were caught once run correctly (two that the runner had given to the wrong suites, one that had run without its jar). On the final code the security sets and every defect whose tests the last fixes touched ran again, and all were caught. The five mutations that survived the first review are caught. Every finding of the review, of the widened review and of the final review has an outcome, fixed, rejected or deferred, with its reason.
- **Publishing:** by the developer's decision the step is not pushed until a code quality, readability and simplicity review has been done. The review is done and waits for the developer's approval. The changes are kept locally, with a recoverable copy of each part outside the repository (A: verification, B: end-to-end digests, C: request identifier and logs, then one stage for each change set of the review). Metrics, tracing and cross-service correlation stay deferred. What is still open at the end of Phase 1 is listed in ARCHITECTURE 15 ("Status of Phase 1") and 11.7.

- **Published (note added 2026-12-26):** approved, committed as 23 separate commits and pushed on 2026-12-24. All three CI jobs passed.

#### 1.11 Web frontend

Added to Phase 1 and approved on 2026-12-26, after a planning report. The design, the steps and their state are in [FRONTEND.md](FRONTEND.md).

- **A document of its own:** ARCHITECTURE.md already has more than 1,600 lines, and the frontend's rules are read by whoever works on the frontend.
- **`fetch` for requests, Axios for the upload only,** by the developer's decision. The upload needs progress and cancellation, which Axios offers through a simple interface; the other requests need no library. The cost is two ways to send a request, so both are kept inside `api/`.
- **React Dropzone, Redux and a player library were left out:** the browser and React already do what this step needs.
- **TypeScript 6, not 7:** the lint tools do not support 7 yet.
- **Browser tests in Python,** to reuse the isolation of the existing end-to-end harness. Two scenarios only, by the developer's decision: they check the whole chain, and the frontend's own tests keep the details. They run on macOS and in Ubuntu 24.04. Three deliberate defects (a wrong address for renaming, a wrong search parameter, the chosen folder not sent) were each caught.
- **Accessibility check:** Lighthouse in Chrome, on the library, the watch page, the dashboard, the progress and the settings page in the dark theme, and on the library and the dashboard in the light one. It found one fault, a list of numbers that a screen reader could not follow (`NumberTile`). It is fixed, and the dashboard was checked again. An automatic check does not replace a person with a screen reader.
- **Known and left for later:** the JavaScript is one file of about 580 KB, above the size at which Vite warns. It matters when the site is served over the internet, not on one computer.
- **Lesson: a tool's own output can look like a secret.** The minified site matched a pattern of the credential scan, which would have kept CI from uploading the logs of a failed run. The tests now build the site outside the folder that is scanned.
- **Decided separately:** an endpoint for the upload limit is a backend change of its own. Whether the frontend replaces the demo player is decided when Phase 3 is planned.

**Work outside the numbered steps:**

- **2026-12-26, the two follow-ups approved with step 1.10.** Kept out of its commits, by the developer's decision.
  - **Maven Wrapper checksum (E2):** `distributionSha256Sum` pins the Maven `.zip`. The file's SHA-512 equals the one Apache publishes, in Maven Central and in the Apache archive. The local Linux image `ci-linux-e2e` now has `unzip`, and the documented backend commands use it. Checked with fresh downloads on macOS and in that image: the right checksum passes and a changed one stops the wrapper. In the plain Temurin image, without `unzip`, the wrapper stops too, as TESTING.md says.
  - **`UploadRequestParts.toString()`** no longer shows the title. `UploadRequestPartsTest` failed first, with the title in the output.
- **2026-12-22, readability refactor of step 1.6 (`5080383`).** Done between steps 1.6 and 1.7, after a review of how the recent code reads. No behaviour change: one private method of `UploadVideoService` was renamed (`beginAndWriteRows`) and its comments shortened; the test fixtures that several upload tests repeated moved into one `TestVideoContent`. Seven files, committed separately from step 1.7 so that each commit has one purpose.

#### 1.12 Courses and folders

Approved on 2026-12-26 (ARCHITECTURE 11.8, PRODUCT UC-19).

- **Built (part 1 of the backend):** migration `V3` (`folders`, `videos.folder_id`); the `folder` package (domain, `FolderService`, `JdbcFolderRepository`, and the endpoints for listing, creating, renaming and deleting). The rules for a user's text moved from `VideoTitle` to `UserText`, because a folder name follows the same ones; the strict id check and the answer to a database failure are shared in the same way (`StrictRequest`, `DatabaseProblem`).
- **Built (part 2 of the backend):** moving a video (`VideoFolderService`), the `folder` filter of the list, and an optional `folderId` on upload. If the folder is gone when the upload ends, the video is saved in no folder.
- **Built (interface):** courses and folders in the library and the sidebar, creating, renaming and deleting them, moving a video by dragging or through its menu, the destination of an upload, and the courses on the dashboard (FRONTEND, "Folders").
- **Development database:** `V3` was applied on 2026-12-26, see [Development database](#development-database).
- **Checks:** 1456 backend tests pass on macOS and Linux; 13 end-to-end tests pass. Five deliberate defects (no lock, videos of inner folders not counted, two courses with one name, emptiness not checked, confirmation always assumed) were each caught.
- **Checks of part 2 and the interface:** 1468 backend tests pass on macOS (1 skipped) and Linux (11 skipped, mostly file-permission tests that need a normal user); 13 end-to-end tests pass; 92 frontend tests pass on macOS and Linux. Five deliberate backend defects (a missing folder not checked, an upload lost with its folder, the wrong folder reported after an upload, the filter ignored, the count not filtered) were each caught. In a real Chrome, with a script that is not kept: creating, renaming conflicts, dragging to a card and to the sidebar, moving with the keyboard only, uploading into a folder, deleting with contents, and a 320 px wide screen.
- **Lesson: a callback of `mutate` is lost when its component is gone.** "Move to folder" closes its dialog at once, so a message given to `mutate` as `onSuccess` would never have appeared. Reading the code found it before a test did. The message is now part of the change itself.
- **Lesson: a test server on a random port can meet another program.** One full run on macOS failed in `VideoUploadHttpTest` with "header parser received no bytes". The test server listened on port 59869, and a desktop program on the same Mac listened on that very port and took the requests. The class passed alone, and the next full run passed. Compare the port in the log with `lsof -iTCP -sTCP:LISTEN` before searching for a defect in the code.

#### 1.13 Deleting and searching

Approved on 2026-12-26 (ARCHITECTURE 11.10 and 11.11).

- **Backend:** `DELETE /api/v1/videos/{id}` (`VideoDeletionService`) and the `title` filter of the list (`TitleSearch`). `PUT /api/v1/videos/{id}/title` renames a video (`VideoRenameService`). No migration.
- **Interface:** "Delete" in the menu of a video, always with a question first; the search box of the library, whose results name the folder of each video.
- **Added on request:** the sidebar shows the folders as a tree that opens and closes, with the videos in it. Before, a video in a folder could not be seen there. "My Library" itself opens and closes too, each video has a small frame and its length, and the menus of the library (rename, move, delete) are in the tree as well.
- **Decision: the search starts with Enter, not while typing.** The text then lives only in the address, with no timer and no second copy to keep in step.
- **Checks:** 1507 backend tests pass on macOS (1 skipped) and Linux (11 skipped); 15 end-to-end tests pass on both, two of them in a browser; 107 frontend tests pass on macOS and Linux. Six deliberate backend defects (jobs not deleted, processing not checked, file not deleted, file deleted before the commit, `like` instead of plain text, letter case not ignored) were each caught. In a real Chrome, with a script that is not kept: searching, back and forward, deleting with the file gone from the disk, deleting a video that another tab plays, the tree in both themes, renaming the video that is open on the page, and a 320 px wide screen.

### Development database

- **2026-12-22: V1 and V2 applied to the local development database (approved by the user).**
  - **Checked first (read-only session):** the container is the `visual-memory` Compose project from `infra/`, on port 5434. Flyway's history table existed but was empty, there were no other objects in `core` or `retrieval`, and there was no data.
  - **Backup:** `pg_dump -Fc` to `data/backups/visual_memory-before-V1-V2-20261222-002236.dump` (git-ignored), checked with `pg_restore --list`.
  - **Run:** the backend jar ran on port 8091 with only `BACKEND_DB_PASSWORD` in its environment. Flyway applied V1 and V2 as `backend_app`; liveness, readiness and db were `UP`.
  - **Verified afterwards:** both tables and their indexes are in `core`, owned by `backend_app`; `ai_app` has no `USAGE` on `core`; `PUBLIC` has no grants; the tables are empty; `retrieval` is unchanged. No clean, repair or data change. The process was stopped by its PID, and its log contained none of the three passwords.
- **2026-12-26: V3 applied (approved by the user).**
  - **Checked first (read-only session):** V1 and V2 applied, no videos and no jobs. The container was stopped; it was started for this work and stopped again afterwards.
  - **Backup:** `data/backups/visual_memory-before-V3-20261226-153552.dump` (git-ignored). It was restored into a throwaway container without a network, which shows more than reading its list of contents.
  - **Run:** the jar built from the sources of `23220d2`, on port 8091, with `BACKEND_DB_PASSWORD` and a temporary storage directory. Flyway applied V3; liveness, readiness and db were `UP`.
  - **Verified afterwards:** `core.folders` and `videos.folder_id` exist with their constraints and indexes; `ai_app` has no `USAGE` on `core`; `PUBLIC` has no grants on its tables. The log had no error and none of the three passwords.

- **2026-12-27: Alembic `0001` and `0002` applied (approved by the user)**, after the backup `visual_memory-before-ai-tables-20261227-103110.dump`.
- **2026-12-27: Alembic `0003` applied (approved by the user).**
  - **Rehearsed first** on a throwaway copy with made-up jobs: a migration that fails in the middle left version `0002` and the data as they were; the real one, `downgrade` and a restore from a backup each kept the data identical.
  - **Checked first:** version `0002`, no connections, no videos, jobs or folders.
  - **Backup:** `data/backups/visual_memory-before-0003-20261227-122638.dump` (git-ignored), restored into a throwaway database without a network and compared.
  - **Verified afterwards:** version `0003`, both columns and their rules, existing data identical, owner and privileges unchanged; the ai-service started and was ready; no password in the logs.

- **2026-12-27: Alembic `0004` applied (approved by the user).**
  - **Rehearsed first** on a throwaway copy with made-up jobs, as for `0003`. **Found:** a backup of `0003` cannot be restored directly over a database at `0004`, because the new table depends on `index_jobs`; the attempt stopped and changed nothing. The way back is `downgrade`, or else dropping `retrieval.thumbnails` and then restoring. Both were rehearsed.
  - **Checked first:** version `0003`, no connections, no videos, jobs or folders.
  - **Backup, kept:** `data/backups/visual_memory-before-0004-20261227-131827.dump` (git-ignored), restored into a throwaway database without a network and compared.
  - **Verified afterwards:** version `0004`; `retrieval.thumbnails` is empty, with its primary key, its foreign key to `index_jobs` and its size rule, owned by `ai_app`, without grants to others; the data and the permissions of everything that existed are identical; the ai-service started and was ready; no password in the logs.

### Lessons

#### Steps 1.11 to 1.13

The lessons of the interface and of folders are in the steps above. From the browser tests:

- **A run in which every test fails can prove nothing.** The first Linux run with deliberate defects "failed" as hoped, but only because no database had started. The unchanged code must pass first, in the same place.
- **A command in the documentation can hold a reason that it does not state.** The Linux command mounted the repository under its own path. That looked like a detail and was changed, and the database could no longer find its SQL file. The reason is now written next to the command.
- **A test that passes alone can fail in company.** The end-to-end modules share a database, so a search also found videos of another module. A test needs names that nobody else uses.

#### Step 1.10

- **(1.10) A reviewer's finding is a claim to test, in the tool that would really run.** The review reported that a failing leak assertion prints the secrets it found. The reviewer had called pytest's assertion rewriter as a library; in real pytest runs at four verbosity levels, with fake secrets, neither the terminal output nor the JUnit XML contained one. The finding is recorded as not reproduced and the existing assertions were left alone; the new test still binds the result to a variable first, which costs nothing.
- **(1.10) A check that passes by finding nothing must show that it could find something.** Three assertions of the new lifecycle test passed by absence: no `ERROR` line (in a form the log might not use), no busy database session for a role name (which might match no session at all), and a migration list written by hand. Each now has a positive control: an ` INFO ` line exists, at least one session of that role exists, and the expected versions are read from the migration directory. Found by the independent review.
- **(1.10) An expected value written from memory can be wrong while the code is right.** The first version of the lifecycle test expected `415` for a declared type that contradicts the content; the documented contract is `400`. The contract table and the handler were read before deciding which side to change, and the test was corrected.
- **(1.10) How a failing assertion reports is part of the test.** With `CI` set, pytest explains a failed `==` with a full diff of both operands. For 20 KB of random bytes against 10 KB that took 13 seconds, against 0.01 without `CI`, and the time grows with the square of the size; at the sizes of the lifecycle test the job would have been cut off at its time limit with no assertion message. Large contents are now compared by length and digest. Found by the second review and confirmed by timing it before changing anything.
- **(1.10) A second witness turns an observation into evidence.** The browser check compared the browser's own request list with Tomcat's access log of the isolated backend, switched on for that run only. Both showed the same ranges and the same `206` answers, so the result does not rest on what the automation tool reports about itself.
- **(1.10) A tool can leave files in the repository that `git status` does not show.** The browser automation created `.playwright-mcp/` in the repository root with a `.gitignore` of its own inside, so Git reported a clean tree. It was found by listing the directory, dated to the check by its creation time, and removed.
- **(1.10) "Not reproduced" is a result, not a fix.** Thirty container starts in the same image, as the same user and with the same host override, each followed at once by a connection, gave no failure. The context-start failure of step 1.9 stays open with its cause unknown, and no readiness workaround was added for a fault that could not be shown.
- **(1.10) Run a leaking defect against the tests meant to catch it, not against the whole suite.** A deliberate defect that never ends the read transaction emptied the pool, and every later test in classes without a short pool timeout waited 30 seconds; the run was stopped by PID after six and a half minutes. On the two test classes that assert the pool is empty, the same defect failed within the normal run time and for the stated reason.
- **(1.10) A logging format in tests must be set up before the first test, not by whichever test starts Spring.** With the JSON format set only in `application.properties`, a test without a Spring context saw plain text when it ran first and JSON when it ran after a context had started; the first full run failed in one such test. A `logback-test.xml` cannot use Spring Boot's JSON encoder, which needs a Spring `Environment`, so a small JUnit extension sets logging up from the application's properties before the first test class.
- **(1.10) A test class run alone is a different run.** The unmutated run of the defect round selected one nested class, so the Spring context started inside that class's captured output, and the startup line with the storage directory made a "no path in the log" check fail. In the full suite another nested class always started the context first, which had hidden the dependence since step 1.9. The checks now read only what the test itself caused. Running every defect's test set unmutated first is what found it.
- **(1.10) A unit test that imitates the container must imitate what the framework reads.** Spring's `OncePerRequestFilter` recognises an error dispatch by the attribute `jakarta.servlet.error.request_uri`, not by the dispatcher type; the first unit test set only the type, so a defect that skipped the error dispatch passed it and only the real-Tomcat test failed. Found by the defect round and confirmed in Spring's bytecode.
- **(1.10) Check what a message contains in the code that builds it.** The plan for this step said `HttpAiServiceClient`'s exception messages carry the ai-service's address and proposed replacing them. Reading the code showed they are built from fixed text, the status and class names; the warning was kept, and a test now pins that the host name is absent.
- **(1.10) Splitting lines is part of parsing.** Java's `\R` and Python's `str.splitlines()` also end a line at U+2028 and U+2029, which the JSON log writer leaves as they are; an event containing one would be cut in two and silently dropped from presence and absence checks. Both helpers now split at line feeds only. Found by the review and shown with a probe.
- **(1.10) A reused build folder can test old code.** Maven compiles a source only when it is newer than its class. Copying the repository's files with their original times made a restored source look older than the class compiled from a deliberate defect, and eleven tests failed for a defect that was no longer in the code. Builds in reused copies now start with `clean`, and the earlier stages were rebuilt in fresh folders, where they passed with their recorded totals.
- **(1.10) A sample of "no change needed" verdicts tests the review itself.** Fifteen such files, read again by an independent reviewer, gave seven confirmed misses, one of them a configuration error that printed the start of a password. The review was widened before anything was changed.
- **(1.10) Measure every path a secret can take, not only the setting meant to hide it.** pydantic's `hide_input_in_errors` removed the inputs from the error's text, but the error object still holds them. Start-up, the Alembic commands, the logs and tracebacks were each measured with made-up values, and what remains is recorded as a limit.
- **(1.10) A framework's own log lines are part of the logging policy.** The project's handlers logged nothing for a `405`, but Spring wrote a warning that quoted the request's method. The fix overrides the one method that writes it; turning the logger category off would also have silenced two other Spring classes.
- **(1.10) Check what a tool downloads before pinning its checksum.** The Maven Wrapper downloads a `.tar.gz` instead of the `.zip` when `unzip` is missing, as in the documented Linux images, and checks the same checksum against it. The change was reported instead of applied.
- **(1.10) An error raised while another is handled carries it along.** A test database that could not start was reported in fixed words, but its clean-up ran inside the `except` block: had the clean-up failed too, pytest would have printed the library's error, with the administrator password, as the context of the new one. The clean-up now runs after the block, and a test makes both fail.
- **(1.10) A deliberate defect's verdict is a claim to check, both ways.** Two defects in the CI credential scan were reported as surviving, because the runner chose the suites by the changed path and never ran the Python tests that run the scan; run against those tests, both were caught. Another was reported as caught, but every test had failed because the build folder held no jar; run again with the jar, it was caught for its own reason.
- **(1.10) A leak check comes before every other check of the same text.** A failed check of a text prints that text. A readiness test compared the logged warnings before it searched them for the run's passwords, so a password logged by mistake would have reached the uploaded test report; a deliberate defect showed it. The search now comes first, as in the end-to-end tests.
- **(1.10) Print only names and counts from a run that may hold a secret.** While that defect was checked, a filter that kept every line containing "failed" printed the failure line, with the throwaway database's password, to the agent's output. The container no longer existed, but the value was removed from every log, and the checks print test names and counts only.

#### Step 1.9

- **(1.9) A framework feature that looks like the requirement must be probed before it is adopted.** The plan was to let Spring MVC handle `Range`. A probe test showed a `416` carrying the whole file, multipart answers and no difference between malformed and unsatisfiable. Then `ResourceRegion`, the documented type for one range, could not be returned from a handler that also returns whole files. The endpoint reads the header itself and lets Spring only copy bytes.
- **(1.9) Frameworks read meaning into exception types.** Spring's resource converter swallows `FileNotFoundException` (a deleted file became `200` with an empty body), and `DisconnectedClientHelper` takes every `EOFException`, and any message with "broken pipe", for a client that left (a shortened file was logged as a disconnect). Storage failures now have a type of their own, created where they happen. Both were found by tests written for the cases, not by reading.
- **(1.9) A test that only speaks HTTP/1.0 cannot see keep-alive bugs.** Every raw-socket test used HTTP/1.0, where the server always closes the connection. The independent review, using HTTP/1.1, found that after a transfer that failed midway the connection stayed open and the next response would have been read as video bytes. Ending the request with an exception is the only way to make the container close it; Tomcat's `CloseNowException` does it without an error log.
- **(1.9) Linux found what macOS did not, again.** With the database stopped, the content route answered `500` on Linux and `503` on macOS: on Linux the request reached a pooled connection that had just died. Behind it was a fault from step 1.3: Hibernate's `EntityManager.find` logs a failed statement and returns `null` inside a transaction, so a lost connection read as "no such video". The fix came with a test that kills the connection deliberately, so it no longer depends on timing or platform.
- **(1.9) An approved decision is still checked against the standard.** Two points of the approved plan ("an empty list element is malformed", "a malformed `Range` is refused before the lookup") contradicted RFC 9110 when the reviewer read its text. They were changed and are reported as changes, not silently.
- **(1.9) Not explained:** in the one Ubuntu run where the stopped-database test failed, the next test class could not start its context (the new container's port accepted the connection and closed it). It did not recur in the next run, and its cause was not found.

#### Step 1.8

- **Flyway needs two pooled connections at start-up.** A test that wanted a pool of one, to prove which connection a statement runs on, could not start its context. The pool now starts with two and is shrunk at runtime (step 1.8).
- **A cleanup failure can replace the failure that mattered.** With `TransactionTemplate`, a query that failed on a terminated connection surfaced as the rollback's "connection is closed" error, which has no SQLSTATE, so an outage looked like an internal error. The catalog service manages its transaction itself and attaches the rollback failure as suppressed. It was found only by killing a real connection between two queries; the unit tests with fakes had passed.
- **An exact limit needs a value exactly one past it, on every path to it.** The offset limit was tested with `10001 × 1`, which a separate guard on the page number already rejects, so loosening the product check to 10,001 broke no test. Only a factor pair of 10,001 (137 × 73) reaches that check alone.
- **A subprocess timeout does not end a run whose grandchildren hold the output pipe.** The deliberate-defect script's 15-minute limit did not fire when a defect leaked database connections and the forked test JVM kept running; the run was noticed stuck and the test process stopped by PID. Test classes over real HTTP now use a short pool timeout so that such a defect fails in minutes.
- **Prepare as many deliberate defects as were agreed.** About 20 were planned and 70 were written, which turned a 20-minute check into more than an hour; the developer had to ask why it took so long.
- **Another library may log what the code carefully does not.** The error handlers log class names only, but Hibernate logged each database error's message itself, and PostgreSQL's messages quote the row. The review found it by reading; the tests had only checked the handlers' own lines. The fix was the library's own narrow switch (`hibernate.jdbc.log.errors`), found in its class file, not a logger level; a first test then showed that the connection pool logs broken connections too.
- **A wrapper exception says where a failure happened, not what it was.** `CannotCreateTransactionException` wraps every failure to begin a transaction. Treating the wrapper as "database unavailable" would answer `503` forever for a configuration error; the causes (connection exception types, SQLSTATE) decide.

#### Work outside the numbered steps

- **Several commits can come out of one working tree without rewinding it.** Three changes were uncommitted at once and overlapped in the same documentation files: the refactor, step 1.7, and the product direction. A snapshot of the files was taken before the third change started, and a patch from `HEAD` to that snapshot was staged with `git apply --cached`, which changes only the index. The working tree was never reversed and re-applied. The staging was checked first on a temporary index (`GIT_INDEX_FILE`): the staged blobs had to be byte-identical to the snapshot. The patches were kept outside the repository.
- **Work that is not a numbered step still belongs in this log.** The refactor above and the lesson before this one were both missing here until the developer asked. The log was updated at the end of each step, so anything done between steps, or while preparing commits, had no moment at which it would be written. Such work now gets an entry under "Work outside the numbered steps" when it happens.

#### Step 1.7

- **A servlet container can answer a request that the framework still processes.** When Tomcat cannot read a body (client disconnect, invalid chunked encoding) it records an error on the request; Spring 7.0 then only logs its own multipart failure and calls the controller anyway, and after the controller Tomcat still forwards to the error page. The failure surfaced as a raw `IOException` in the controller, and the response came from Boot's `/error`. Found by the independent review with a real Tomcat, confirmed in `DispatcherServlet.checkMultipart`.
- **A test that sends and closes, then asserts, can assert before the server has done anything.** The first disconnect test passed whatever the server did. It now waits for a request listener to report that very request finished (counted by a test header, so another test's late notice cannot satisfy it).
- **Two libraries can parse the same header differently.** Spring keeps the quotes of `boundary=""`, Tomcat reads it as empty; the classification read it Spring's way and called a client error a server failure. Found by a surviving deliberate defect.
- **A limit test must show which limit answered.** The service checks the file size too, with the same status and code, so the container's 413 is told apart by `instance: about:blank` (no route matched yet). Without it, the HTTP test could not tell which limit answered (found by the second review).
- **One deliberate-defect run at a time.** Two runs started by accident shared the copy directory and the results file; the BASELINE then reported 0 tests. The script now takes a lock and stops when the BASELINE does not pass.
- **A test skipped as root is not run in the root Linux container.** The temporary-directory tests are skipped there; they were run in the same image as a normal user, and CI's skip count shows it runs as a normal user.

#### Step 1.6

- **Run the deliberate-defect script on an unchanged copy first.** The first round reported every defect as caught by the same four tests: the scratch copy lacked `infra/`, so no test context could start. A baseline run, which must pass, now comes before the defects.
- **An exception type is not proof of what the database did.** A commit can fail after the data was committed (lost reply, failing after-commit callback), and Spring's commit of a locally rollback-only status rolls back without any exception. The upload service therefore checks rollback-only itself and keeps the file whenever the commit outcome is not proven.
- **A leaked transaction makes a suite hang, not fail.** Without a commit, every test kept a pooled connection until the pool was empty, and each later test waited 30 seconds for one. A short connection timeout in the test class turns this into a quick failure.

#### Step 1.5

- **A test can pass for the wrong reason.** Two tests rejected malformed EBML input, but the input already failed at an earlier check, so the rule they were named after was never reached. The deliberate-defect check exposed both. A negative test needs input that is valid in every way except the one rule under test.
- **`SequenceInputStream` closes each inner stream when it reaches its end,** not only on `close()`. An experiment and the JDK source showed it. Joining a prefix with the caller's stream would therefore have closed a stream the caller owns. A small wrapper that ignores `close()` keeps the ownership contract.
- **Compatible brands are not a format signal.** A real M4A (audio) file lists `isom` among its compatible brands, so accepting MP4 files by compatible brand would let audio files through. Generating real files with ffmpeg settled this faster than reading summaries of the ISO specification, which is not freely available.

#### Step 1.4

- **`ATOMIC_MOVE` overwrites.** A probe on macOS and Ubuntu showed that `Files.move(..., ATOMIC_MOVE)` silently replaces an existing target, while `Files.createLink` fails with `FileAlreadyExistsException` (also when a symbolic link, even a dangling one, holds the name). The original step 1.4 plan used `ATOMIC_MOVE` and would have broken the no-overwrite rule. Check the exact semantics of a file operation before relying on it.
- **A default relative path is resolved from wherever the process starts.** The E2E tests start the backend jar from `ai-service/`, so the default `../data/storage` would have pointed at the real development directory. Every test that starts the application now sets its own temporary storage directory, and a test guards it.
- **A defect that hangs is not caught, it is only noticed.** A loosened size check made the storage code loop forever, and the test run never ended. A class-level `@Timeout` in a separate thread turns this into a failure: in the same thread, a busy loop ignores the interruption.
- **Check that a deliberate defect compiles.** One "caught" defect in the first round was really a compile error (it removed the only call that threw the caught exception). The script now reports compile errors separately.
- **A hard link is a second name for the same data.** If the temporary name is left behind after publishing, deleting the stored file does not free the space. The independent reviewer caught a Javadoc that called the leftover harmless.

#### Steps 1.1 to 1.3

- **Surefire `.txt` summaries undercount `@Nested` tests.** The outer class reports `Tests run: 0`; the XML report and Maven's final summary line are the reliable counts. Found when a summing script reported 104 instead of 162. Now noted in TESTING.md.
- **A role without `USAGE` on a schema cannot even resolve names in it.** `has_table_privilege('core.videos', ...)` run as `ai_app` fails with a permission error instead of returning `false`. Privilege checks for another role run as `backend_app` with the role as an argument.
- **A guard test that has never failed proves little.** The new domain tests passed on the first run, so two deliberate defects were introduced (a Spring import in the domain, a 201-character title limit) to confirm the guards catch them, then reverted.
- **Match the database's measuring rules, not Java's defaults.** `char_length` counts code points and `btrim` trims only spaces, while `String.length()` counts UTF-16 units and `strip()` trims all whitespace. The domain uses code points and space-only trimming.
- **Review before reporting, not after being asked.** Step 1.2 was reported done, and only a later review (prompted by the user) found a test that could pass while the code was wrong, an invariant the domain did not tie (storage key vs. id) and dead code. Every step now ends with a re-read, an independent review and deliberate-defect checks, repeated until nothing is left to fix.
- **Verify a reviewer's claims against the database, both ways.** The second review said NUL and C1 control characters might behave differently in PostgreSQL. A probe showed: NUL is rejected, unpaired surrogates are silently corrupted to `?` (worse than suspected), and C1 characters are treated exactly like the domain treats them (not a problem). Each result is now pinned by a test.
- **Java and PostgreSQL order UUIDs differently.** `UUID.compareTo` compares signed numbers; PostgreSQL compares unsigned bytes (the order of the lowercase text). A tie-break test failed until its expectation used the text order.
- **`@Repository` translates every exception, not only database errors.** An argument check's `IllegalArgumentException` became `InvalidDataAccessApiUsageException`, so the domain contract now promises only "an unchecked exception".
- **The deliberate-defect check found a missing test.** Removing `flush()` from the video adapter broke no test; the "error before commit" test existed only for jobs. A matching video test was added.
- **The explicit flush is what makes a misuse fail loudly.** With the adapter's `flush()` removed, `add` inside a read-only transaction wrote nothing and reported success. Spring's default ("soft") read-only mode suppresses flushing (`HibernateJpaDialect.prepareFlushMode`) and marks the connection read-only. So without the explicit flush nothing is sent, and with it PostgreSQL refuses the insert. A test now pins the loud failure.

## Phase 2 — Background processing and indexing

**Status:** in progress. The plan was approved on 2026-12-27. Steps 2.1 to 2.13 are built.

**What works after step 2.13:** the ai-service accepts a job, and its worker reads the video, chooses a thumbnail and collects pictures as evidence. From results of an analysis it would make vectors of the text, build a search index and make it the active one of the video. It survives crashes, restarts and a database that goes away. The backend can take over the thumbnail of a job into its own database. **Not yet:** the backend sends no jobs (from step 2.14 on) and does not ask for them (step 2.16), so nothing of this happens for an uploaded video and the user sees no change. No model exists, so speech, text and pictures are not analysed; the way to do it is built and tested with simulated models.

| Steps | Commit | CI |
|-------|--------|----|
| 2.1 to 2.4 | `322c2bc` | [52081618223](https://github.com/Noamka3/visual-memory/actions/runs/52081618223) |
| 2.5, 2.6 (and `ce4bf48`, changes from other websites) | `58859a6` | [52089504349](https://github.com/Noamka3/visual-memory/actions/runs/52089504349) |
| 2.7 | `d9bf272` | [52093848201](https://github.com/Noamka3/visual-memory/actions/runs/52093848201) |
| 2.8 | `5c23544` | [52099858171](https://github.com/Noamka3/visual-memory/actions/runs/52099858171) |
| 2.9 | `1578bfd` | [52102188256](https://github.com/Noamka3/visual-memory/actions/runs/52102188256) |
| 2.10 | `72ba354`, corrected in `c1ee8ba` | [52109771644](https://github.com/Noamka3/visual-memory/actions/runs/52109771644) **failed** in the end-to-end job, see step 2.10; [52111892820](https://github.com/Noamka3/visual-memory/actions/runs/52111892820) green |
| 2.11 | `2f0fe15` | [52183348457](https://github.com/Noamka3/visual-memory/actions/runs/52183348457) |
| 2.12a | `59674f0` | [52272806303](https://github.com/Noamka3/visual-memory/actions/runs/52272806303) **failed** in one browser test, because of an older defect in the frontend, see step 2.12a; [52275895655](https://github.com/Noamka3/visual-memory/actions/runs/52275895655) green with `db6e46b` |
| Correction: changed pictures | `838b701` | [52290462620](https://github.com/Noamka3/visual-memory/actions/runs/52290462620) |
| 2.12b | `3b07f9a` | [52479065479](https://github.com/Noamka3/visual-memory/actions/runs/52479065479) |
| Correction: borders and end of a video | `3a4179c` | [52497977018](https://github.com/Noamka3/visual-memory/actions/runs/52497977018) |
| 2.12c | `e99a089` | [52513383598](https://github.com/Noamka3/visual-memory/actions/runs/52513383598) |
| Correction: private text in the log, stopped worker | `89d480f` (with `84ca807` and `ca306bf`, which only change `.gitignore`) | [52577917027](https://github.com/Noamka3/visual-memory/actions/runs/52577917027) |
| 2.13a | `cd11b13` | [52707184728](https://github.com/Noamka3/visual-memory/actions/runs/52707184728) |
| Correction: videos lost in a power cut | `8aeceb1` | [52709567502](https://github.com/Noamka3/visual-memory/actions/runs/52709567502) |
| 2.13b | `e232bb2` | [52714732526](https://github.com/Noamka3/visual-memory/actions/runs/52714732526) |
| Stage A1 | `5af7428` | [52764954635](https://github.com/Noamka3/visual-memory/actions/runs/52764954635) |
| Plan: files without a video (documentation) | `db07a96` | [52768932867](https://github.com/Noamka3/visual-memory/actions/runs/52768932867) |
| Updates of dependencies | `4d1443e` | [52774209442](https://github.com/Noamka3/visual-memory/actions/runs/52774209442) |
| 2.13c | `0c759f1` | [52786100763](https://github.com/Noamka3/visual-memory/actions/runs/52786100763) |
| A2 compared with the code (documentation) | `d5619cb` | [52789601890](https://github.com/Noamka3/visual-memory/actions/runs/52789601890) |
| FastAPI 0.168.4 (Dependabot, pull request 2) | `555ba46` | [52799377770](https://github.com/Noamka3/visual-memory/actions/runs/52799377770) |
| Correction: cancelled uploads | `8a1a764` | [52300269196](https://github.com/Noamka3/visual-memory/actions/runs/52300269196) |

**Goal:** an uploaded video is processed in the background, and no job is lost or done twice when a service stops. The duration, the thumbnail, the segments and the pictures are real. Speech, on-screen text and embeddings come from stand-ins, *since step 2.11 only in the tests*; the real models are Phase 3.

**How we work:** one step at a time, together. Each step is explained first, built after approval, and tested in the same step. Every log line about a job carries its id from the start; step 2.20 completes and checks this. No monitoring system is added.

The decisions approved with the plan are in ARCHITECTURE.md, Section 5.7. The plan is the developer's list of steps, with the additions agreed on.

### Steps

| Step | Group | What is built | Status |
|------|-------|---------------|--------|
| [2.1](#21-tables-for-jobs-and-segments) | Accepting jobs | Tables for the processing jobs and the segments, with Alembic | implemented |
| [2.2](#22-the-processing-job) | Accepting jobs | The processing job and its allowed status changes | implemented |
| [2.3](#23-repository-for-the-jobs) | Accepting jobs | Repository for the processing jobs | implemented |
| [2.4](#24-the-job-api) | Accepting jobs | Internal API that accepts a job once, however often it is sent | implemented |
| [2.5](#25-the-worker) | Running jobs | Worker that takes jobs from the queue and runs them in the background | implemented |
| [2.6](#26-recovery) | Running jobs | Recovery of jobs cut off by a crash or a restart | implemented |
| [2.7](#27-reading-the-videos-facts) | Processing a video | Reading the video's facts with FFprobe: duration, resolution, frame rate, sound; a time limit for every external program | implemented |
| [2.8](#28-choosing-the-thumbnail) | Processing a video | Choosing and keeping the thumbnail | implemented |
| [2.9](#29-dividing-the-video-into-segments) | Processing a video | Dividing the video into segments | implemented |
| [2.10](#210-visual-evidence) | Processing a video | Sampling frames along the video, independent of the segments (ARCHITECTURE §6.3). One every 2 s, and skipping frames that show nothing new | implemented |
| [2.11](#211-analysis-without-real-models) | Processing a video | Pipeline for speech, on-screen text and visual vectors in batches, tested with simulated models; real extraction of the sound | implemented |
| [2.12a](#212a-keeping-the-results) | Processing a video | Saving the results and the progress of every analysis in PostgreSQL, and going on after a crash | implemented |
| [2.12b](#212b-the-search-index) | Processing a video | Building the segments, **with their settings and a version of the method**, and an explicit reference to the active index of a video | implemented |
| [2.12c](#212c-vectors-of-the-text) | Processing a video | Vectors of text for the segments, with a simulated model in the tests | implemented |
| [2.13a](#213a-asking-about-a-job) | Connecting the backend | New calls from the backend to the ai-service: the state of a job and its thumbnail | implemented |
| [2.13b](#213b-taking-over-the-thumbnail) | Connecting the backend | Storing the thumbnail in the backend, in its database, with migrations `V4` and `V5` | implemented |
| [A1](#stage-a1-less-of-ffmpeg-for-a-video) | Security, before 2.14 | What ffprobe and ffmpeg may do with a video that nobody has checked. *The stages A1, A2 and B were added on 2026-12-30, after a security research that the developer asked for* | implemented |
| [A2](#stage-a2-what-is-done-and-what-is-left) | Security, before 2.14 | Uploads: how many at once and how much disk space stays free (4 and 5 GB as settings to start with), slow uploads, and listening only on the own computer. *Two smaller requirements were built with step 2.13c* | implemented |
| [2.13c](#213c-one-backend-and-no-temporary-files-left) | Connecting the backend, before A2 | One backend for each storage directory (a lock), and removing the temporary files that a crash or a power cut left behind (ARCHITECTURE §10.5) | implemented |
| [2.13d](#213d-no-file-without-a-video) | Connecting the backend, before A2 | No file without a video: a note in the database before every upload and with every deletion, recovery at the start, and an identifier that ties the database to its storage directory (migration `V6`, ARCHITECTURE §10.5). *Added on 2026-12-30 by the developer* | implemented |
| [B](#stage-b-videos-are-decoded-in-containers) | Security, before 2.14 | Decoding in a container without rights, secrets and network. **Must:** no access to other videos or to the Docker socket, limits by the system, everything it returns is untrusted, recovery when it or the service is killed. To be compared first: one container that stays, or a new one for each video | implemented |
| 2.14 | Connecting the backend | Dispatcher that sends waiting jobs. **Acceptance requirement:** the backend may not hang on its own database either, if that no longer answers (ARCHITECTURE §11.2) | not started |
| 2.15 | Connecting the backend | Retries with exponential backoff and jitter; built together with 2.14 | not started |
| 2.16 | Connecting the backend | Poller that follows the progress. **Acceptance requirement, before it asks automatically:** a question may not hang on a database connection that no longer answers; and what happens to connections if the answers are no HTTP is decided (ARCHITECTURE §11.2) | not started |
| 2.17 | Connecting the backend | Keeping video and job status in step; processing a failed video again. **Must:** lock the video before a further job is added, and add one only after the previous job has ended (ARCHITECTURE §10.1) | not started |
| 2.18 | What the user sees | Deleting a video together with everything derived from it | not started |
| 2.19 | What the user sees | Status, duration and thumbnail in the interface; "Try again" and "Processed". **Must include** a check that Safari and Firefox count the time of a video as Chrome does, also for files that start late (ARCHITECTURE §6.3) | not started |
| 2.20 | Closing | Logs: following one job through both services | not started |
| 2.21 | Closing | Tests of the whole system for crashes, concurrency, duplicates and recovery. **Must include** killing the real ai-service in the middle of a video, starting it again, and finding the job finished with one set of results. **Must also include** an external program that outlives the killed service and runs next to the restarted worker: decide whether it must be ended, on macOS and Linux, and show that it cannot damage results | not started |
| 2.22 | Closing | End-to-end tests, review, documentation and CI | not started |

**Deferred items of Phase 0 handled here:** the query deadline of the pooled engine (M4), with step 2.3; the repeated warning on every failed health check (L1), with step 2.20; a linter for Python (Ruff), with step 2.1.

#### 2.1 Tables for jobs and segments

`0001_create_index_jobs.py` and `0002_create_segments.py`, the first migrations of the ai-service, and their description for SQLAlchemy in `app/db/models.py`. The rules are in ARCHITECTURE §10.1. Tables only: nothing writes to them yet.

- **Decided with the developer:** vector columns without a fixed size, and `simple` for the word search.
- **Ruff 0.17.8**, checked in CI: its default rules, lines up to 120 characters. Formatting changed existing test files, without changing what they test.
- **Applied to the development database** on 2026-12-27, after a backup. The existing tables were not touched.

#### 2.2 The processing job

`app/jobs/index_job.py`: `JobStatus`, the table of allowed transitions, and `IndexJob`, an immutable object with one action per transition (`start`, `succeed`, `fail`, `requeue`). The rules are those of ARCHITECTURE §5.5. It uses neither the database nor HTTP; the repository of step 2.3 connects it to the table.

#### 2.3 Repository for the jobs

`app/repositories/index_job_repository.py`: `add_if_absent`, `find`, `claim_next` and `save_if_running`. It works inside the caller's transaction, so that a job's result and its segments can later be saved together. `claim_next` locks the oldest waiting job with `FOR UPDATE SKIP LOCKED` and applies `IndexJob.start`, so the rules stay in one place; the design's single `UPDATE` (ARCHITECTURE §5.5) has the same effect. `current_step` is not set by the claim but by the pipeline.

- **M4, handled in part:** PostgreSQL stops an application query, or its wait for a lock, after 5 s (`DB_STATEMENT_TIMEOUT_MS`). A connection cut off without notice by the network is still not bounded (ARCHITECTURE §11.4).

#### 2.4 The job API

`POST /v1/index-jobs` and `GET /v1/index-jobs/{jobId}` (`app/api/index_jobs.py`), `IndexJobIntake` (`app/jobs/intake.py`), and one form for all errors (`app/api/problems.py`). A job is committed before the `202` is sent. The service now creates its pooled engine at start-up, without connecting, and closes it at shutdown.

**Security review of steps 2.1 to 2.4, requested by the developer:**

- **Found and fixed: values of a refused row in error texts.** PostgreSQL quotes the whole row in its message, and SQLAlchemy adds the parameters. Later that would be transcripts. The error handler logs only the error's class and SQLSTATE, and the engine hides the parameters. Code that handles a database error elsewhere must follow the same rule.
- **Checked:** the database password is in no error text, with a wrong password and without a connection. All values are bound parameters.
- **Only the video's own file:** `storageKey` must be exactly `videos/<videoId>.mp4` or `.webm`.
- **Requests from a web page to the local service:** FastAPI reads a body as JSON only when its content type says so, which a page cannot send to another origin without permission. The tests cover a text body and a body without a content type; the second was added after a deliberate defect was not caught.
- **Known limits, unchanged:** the internal API has no authentication and the connection to PostgreSQL is not encrypted. Both are acceptable only while everything runs on one computer (ARCHITECTURE §11.3 and §17.7). Known vulnerabilities in the installed packages were not checked.

#### 2.5 The worker

`app/jobs/worker.py`: `IndexJobWorker`, one background thread that the service starts and stops. It claims a job, commits, processes the video with no transaction open, and saves the outcome in a second transaction. When no job is waiting it looks again after a second (`WORKER_IDLE_SECONDS`); `WORKER_ENABLED=false` runs the service without it. What is done with a video is behind the `VideoProcessor` protocol; `IndexingPipeline` is still empty, so a job succeeds without any result until steps 2.7 to 2.12 fill it. The backend sends no jobs before step 2.14.

- **Failures:** `ProcessingError` has a text that is safe to show and is saved with the job. Any other error is saved as a fixed text; the log gets its type and place, not its message.
- **Database outage:** the worker goes on trying and logs only the beginning and the end of the outage.
- **Known limit (M4):** if the network to the database is cut without notice in the middle of a query, the worker waits until the operating system gives up on the connection. The end-to-end test with a stalled network showed it. Unlikely while the database is on the same computer; to be handled before they are separated.
- **Shutdown:** waits up to 5 s for the current job. A job that is cut off stays `RUNNING`, and so does one whose outcome could not be saved during an outage. Step 2.6 returns them to the queue.

#### 2.6 Recovery

The rules are in ARCHITECTURE §5.5, "As built in step 2.6". `IndexJob.recover` decides between another attempt and a failure, `IndexJobWorker` decides when, and `SingleWorkerLock` (`app/jobs/single_worker_lock.py`) makes sure there is one worker.

- **Tested:** a restart, used-up attempts, a connection that breaks around each of the worker's commits with and without the change being saved, a real outage in the middle of a job, and a killed process that held the lock.
- **Found while reviewing the lock:** its file was first in the temporary directory. A test showed that a second worker could start once the file was deleted, and systems clean that directory. It is now in a directory that is not cleaned. The lock's whole life is tested with real processes: a normal stop, a kill, a second service, and a job that outlives the shutdown.
- **Not tested yet, and an acceptance requirement of step 2.21:** killing the whole service in the middle of a video. It becomes possible when the pipeline does something.

#### 2.7 Reading the video's facts

Complete: `d9bf272`, green in [run 52093848201](https://github.com/Noamka3/visual-memory/actions/runs/52093848201), and migration `0003` is applied to the development database. The design, the limits and what is not enforced are in ARCHITECTURE §6.2, "The Probe step as built". Migration `0003_add_job_duration_and_retry_time.py` adds `index_jobs.duration_ms` and `retry_at`.

- **Measured before the limits were chosen:** a scan of a real 571 MB WebM took 0.1 s, and one of a made-up 35 MB file with 1.35 million tiny packets 2 s (on the developer's Mac; the files were probably cached).
- **Changed from the approved plan:**
  - The scan has no limit on its total output, because a valid video can exceed 1 MB. It is processed line by line in constant memory.
  - ffprobe's error texts are discarded and not read. Its numeric error code, in the normal output, tells a damaged file from a problem of the computer.
  - A proper shutdown gives the attempt back. Otherwise three restarts during one long video would fail it.
  - After a temporary problem the job waits for 30 s. The time is saved in the new column `retry_at`.
- **Found in the verification that the developer asked for:**
  - ffprobe's error number was trusted too much: a disk that fails in the middle of a file looks like a damaged file. See ARCHITECTURE §6.2, "Telling a damaged file from a failing disk".
  - The delay was first a pause of the whole worker, which held up all other jobs and was forgotten at a restart.
  - After a killed service, ffprobe goes on running. Moved to step 2.21.
  - The full reading of the file ran more often than needed, blamed the video when the disk hung, and could wait without end for a program that does not react to `SIGKILL`. All three were fixed. Measured on the developer's Mac: 571 MB in 0.2 s (probably cached), with less than 1 MB of memory.
- **Lesson:** a test with a stand-in shows that the code handles an answer, not that the real program ever gives it. Which answers it gives has to be tried with the program itself.
- **Changed from step 2.2:** a started job has the step `probe` from the beginning, as ARCHITECTURE §5.5 says, so a failure shows where it happened.

#### 2.8 Choosing the thumbnail

The design is in ARCHITECTURE §11.9. `picture_quality.py` measures, `thumbnail_maker.py` chooses, `ThumbnailRepository` saves, migration `0004_create_thumbnails.py` creates the table. Complete: `5c23544`, green in [run 52099858171](https://github.com/Noamka3/visual-memory/actions/runs/52099858171), and the migration is applied to the development database.

- **Measured first, on example frames:** brightness alone cannot decide. A dark slide with one line had an average of 9, a slide that was still fading in 25. Contrast separated them (11 and 2.4).
- **Now saved during the processing:** the duration and the current step, before the thumbnail is made.
- **Found in the verification that the developer asked for:**
  - A job that ended early could overwrite its saved duration and step with the old values, if the database was away at that moment. The worker now remembers only the job and the error, and applies the error to the *saved* state of the job, in the same transaction that saves the end.
  - A false claim about the shape of the points (SAR) made ffmpeg use up to 1.5 GB. See ARCHITECTURE §11.9.
- **Lesson:** a change in the number of transactions moved the place where the recovery tests cut the connection, and two of them went on passing without testing what their names say. They now also check that the connection was really lost.

#### 2.9 Dividing the video into segments

`app/indexing/segmentation.py`, one function and the `Segment` it returns. The rules, and what the later steps have to take from here, are in ARCHITECTURE §6.2, "Segments as built". Nothing is saved yet.

- **Decided with the developer:** 10 s with 2 s of overlap as a first baseline, a shorter last segment instead of one moved backwards, and no saving before step 2.12.
- The settings are in milliseconds and not in seconds, so no fraction is ever converted.
- **Added after the developer's review of the research:** evidence, retrieval segments and topics are three separate things (ARCHITECTURE §6.3, with the papers and the evaluation plan). The earlier design took "N frames per segment", which would have tied the sampling to the segment length and decoded every overlap twice; it was changed. The code of this step did not have to change: it uses only the duration.

#### 2.10 Visual evidence

The clock, the design, the limits and the experiments are in ARCHITECTURE §6.3. `frame_extractor.py` runs ffmpeg, `frame_selection.py` chooses, `evidence_files.py` keeps the files, `evidence_step.py` goes from part to part and recovers. Migration `0005_create_visual_evidence.py` (not applied to the development database yet).

- **The first idea did not survive real videos.** Comparing squares found every small change in made-up pictures, but kept 600 of 600 pictures of a real lecture, because the speaker's camera moves in a corner. The advantage over a fixed interval is real only in quiet videos.
- **An experiment of our own was wrong at first:** the short events began at regular times, which favoured some methods. With random times the advantage in moving videos disappeared.
- **Checked before writing code:** whether the player's time is the file's time. It is, also for files that start late, and this uncovered that the duration of step 2.7 was too short for such files.
- **Found by a test of the disk limit, a mistake from step 2.7:** if a program ended by itself in the moment it was to be stopped, macOS refused the signal and that error hid the real reason. A shutdown could have been taken for a disk problem. Fixed.
- **Found only on Linux:** its older ffmpeg reports a success for a damaged video with most pictures missing. The step now compares what the file contains with what was seen, and does not ask ffmpeg.
- **CI failed although everything passed locally.** Two test files looked for ffprobe while they were loaded. The end-to-end job loads them too, and has no ffmpeg; the local Linux image had it. The tests now look for it when they run, and the end-to-end tests are run locally in an image without it. The product code was not affected.
- **Found in the last review:** a limit of 5% alone would have accepted 31 missing seconds in a row, or 36 minutes cut off a video of twelve hours. A limit for a row of seconds was added, and the missing seconds are now saved.
- **Lesson:** a new setting with a path needs a value of its own in the tests from the first run. One run wrote two test pictures to `data/evidence`, a directory that did not exist before; they were removed. Now a test that points there fails at once, and at the end of every run the whole `data` directory is compared with its state at the start (`tests/conftest.py`).

#### 2.11 Analysis without real models

The design and what the later steps have to do are in ARCHITECTURE §6.4. `app/ml/` has what a model must deliver and the checks of its answers; `analysis_step.py`, `analysis_stages.py` and `analysis_results.py` run it in batches; `audio_extractor.py` takes out the sound. No migration, no dependency, no change of the API.

- **Decided with the developer:** evidence is saved after each batch and segments only at the end; the sound is extracted for real and not kept; simulated models only in `tests/`; a failed analysis still fails the job; the vectors of text move to step 2.12, because they depend on the segments.
- **Why real sound now:** the danger is not in the speech model but in the clock. In a first experiment, sound that begins one second late came one second too early.
- **Found by an experiment before the code:** in the extracted file, damaged sound and silence are the same. So ffmpeg lists what is in the file and what it decoded.
- **Found by an independent review, and fixed:** sound that changes from mono to stereo moved everything after it by five seconds; ten missing seconds in a row were accepted if they lay on the border of two batches; sound that begins late in a WebM file reported a missing second that was not missing; vectors of another size could have been mixed with older ones.
- **30 deliberate defects in the critical rules.** Five were not noticed at first. One changes nothing, because ffmpeg turns the option on by itself. For the other four, tests were added, and they are noticed now, as are six further ones in the corrected code.
- **A focused check before the commit, asked for by the developer,** found two weak tests and no fault in the product code. The test for twelve hours looked only at vectors, so speech or text that piles up would have passed; it now counts the results of every kind that exist in memory. The end times of the batches were not checked. 11 more deliberate defects were noticed in the end. All 16 end-to-end tests also passed on Ubuntu with ffmpeg.
- **The protection of the `data` directory worked:** it stopped a new test that had no directory of its own.
- **Not shown in this step:** going on after the end of the process. That came with step 2.12a.
- **Lesson:** all tests of the sound passed at the first run, and the sound could still move. The tests had varied when the sound begins, and not whether it changes. A reviewer who does not know the reasons for a design tries other files.

#### 2.12a Keeping the results

Step 2.12 was divided into three parts after a research of its own. The design is in ARCHITECTURE §6.4, the attempts in §5.5. Migration `0006_create_analysis_runs.py` (not applied to the development database, which is still at `0004`).

- **What the research changed.** Results of step 2.11 belonged to a job. A second job for the same video, needed to replace one model, would have repeated all three analyses. They now belong to the video, with their full identity, and nothing is deleted when it changes. Tried out before the decision: 47 killed processes and 6 crashes of PostgreSQL on a prototype of the save, a model of the retry rule that never ended as soon as old results were deleted, and a replaced file that size alone did not show.
- **No new infrastructure.** RabbitMQ, Celery and Temporal were compared. The difficult part, saving the same result only once, would have stayed ours with each of them.
- **Crashes are real now.** `tests/integration/test_crashes.py` starts the worker as its own process and kills it with SIGKILL while a model works, before and after commits, and between analyses; it leaves a running ffmpeg behind that goes on writing; and it kills a process of PostgreSQL. Afterwards the results must equal those of an undisturbed video, and the calls of each model are counted.
- **Found by the independent review, and fixed:** a file replaced in the middle of the pictures, with the same size and a restored time, gave a job with pictures of both files; a file that was just being replaced could fail the job for good; the end of a job wrote an old counter back; a job could refer to a run of another kind.
- **35 deliberate defects.** One was not noticed at first, and an important one: saving the counter and the results in two transactions. The test killed the process at a place of its own choice and not at the commit. It now watches the commits themselves.
- **Lesson:** a crash test proves something only about the moment at which it crashes. The moment has to follow from the guarantee, here from the commit.
- **Lesson:** a test that crashes something shared harms its neighbours. The crash of PostgreSQL has a database of its own.
- **CI failed because of an older defect in the frontend.** A video was uploaded, and its folder still said "No videos here yet". When an upload ended while the list was loading for the first time, TanStack Query waited for that first answer, from before the upload, and sent no new request. The video itself was saved. Holding back the first answer in a real browser gave the same screen as in CI; that this delay happened in CI too is likely, not proven. Running requests are now cancelled before the data is loaded again (`loadAgain.ts`), after uploads and after every change in the library.
- **Lesson:** a test that fails once in many runs can show a real defect. Running CI again would have hidden it.

#### Correction after 2.12a: a picture that changed

- **Found by a review** of the code, and reproduced before anything was changed: a kept picture was replaced by another content of the same size. The job succeeded with the result of the wrong picture, and **a second job, with the right picture, used the wrong result again** without asking the model.
- **Reason:** only the size of the files was compared, and the identity of a run was calculated from the SHA-256 in the database, not from the files.
- **Now** the SHA-256 is compared at the beginning of every further attempt and after every batch (ARCHITECTURE §6.4, with the limits). The version of the method was raised, so earlier results are not used again.
- **The independent review** of the correction found one more case: a picture that cannot be read at all made every attempt stop at the same place, until the job failed for good. Now it is collected again.
- **Lesson:** a test can compare with the damaged thing itself. The first version of one new test passed on the faulty code, because it calculated the expected result from the file that had been changed. Running new tests on the old code first showed it.

#### Correction after 2.12a: an upload that was cancelled too late

- **Found by a review**, and reproduced in a real browser: in 4 of 24 tries the server had saved the video although the user cancelled, and the page neither showed it nor said anything. The shown progress is behind: Axios reports it about three times a second.
- **Now** a message says that the video may still appear, and the library is loaded again (FRONTEND §4, with the limit). Nothing is deleted automatically.
- **Lesson:** the obvious correction did not work. Loading the list right after cancelling showed none of 7 saved videos, because the server finished a moment later. Only measuring this moment gave the right time.

#### 2.12b The search index

The design is in ARCHITECTURE §6.5. Migration `0007_create_search_indexes.py` (not applied to the development database, which is still at `0004`).

- **Decided with the developer:** several indexes of one video side by side, with one explicit active one; building and publishing are two transactions; a job accepted earlier never replaces the index of a later one that has published; no index replaces one that has an analysis it lacks; the job succeeds all the same; a picture belongs to every segment in which it was shown.
- **Simpler or different than planned:** a video without an active index has no row in `active_indexes`, instead of a row with an empty reference. The publishing job is saved, and its place in the order is looked up. A fifth outcome, `SIMULATED`, was added: without it a simulated index would only have been refused by the database, and the job would have been tried again for nothing.
- **Tried out before the decision:** a comparison in the same statement as the lock let the older job win, because the statement still saw the old state of the other table. In a still video, 11 of 15 segments had no picture when only the moment of the picture counted.
- **Crashes are real:** the worker is killed before, while and after the index is built, while it is published, and right after the end; PostgreSQL is killed while the index is built. Nothing partial was left, no model was asked again, and the earlier index stayed active.
- **31 deliberate defects, three not noticed at first:** the missing lock, because the two jobs never met in the short time that the lock protects; publishing the index of a failed job; and a wrong order of the existing jobs, which the test data hid by chance.
- **Found by the independent review, and fixed:** a kept picture could be in no segment at all. If two parts of the evidence meet in the middle of a second, that second can be noted as missing although a picture of it was kept. The test for "no kept picture is lost" had missed it, because it assumed that this cannot happen. Also, segments without text had the JSON value `null` instead of an empty column. The correction was checked with a real video of 12 minutes, in which nothing had been lost before either, and with a made one of 11 minutes that meets the rare case: one picture was in no segment before, and none after.
- **Found with it, not corrected here:** the falsely missing second itself comes from step 2.10, and can even make a video with damaged places fail. Its correction follows below.
- **Lesson:** a comment "as in reality" in a test is a claim, and needs a check like every other one.
- **Lesson:** a test with two threads shows only the order that it forces. The test of the lock now stops the older job exactly between its comparison and its change.

#### Correction after 2.12b: a second that was falsely missing

- **Found** by the review of step 2.12b in the code of step 2.10. If two parts of a video met in the middle of a second, this second could count as missing although it was seen. First it seemed to be only a warning too many. An experiment showed more: a video with five damaged seconds, which is accepted, failed for good.
- **Now** every part ends with a whole second (ARCHITECTURE §6.3).
- **The obvious correction alone would have lost pictures.** With borders at whole seconds, a video that begins at 0.4004 s and has its pictures at whole seconds lost the picture at every border, because ffmpeg cuts at the exact time and everything else counts milliseconds. The old code had the same defect for other videos.
- **Checked with parts of the real length:** a process killed by SIGKILL after its files were written, and in the second part; and a job begun with the old code and finished with the new one. All gave the same 640 pictures as an undisturbed run.
- **The independent review found a second way to lose a picture at a border,** with uneven picture times: ffmpeg began at a key frame after the border. The old code had it too. Reading 30 s earlier seemed to solve it, until gaps of 31 and 60 s were tried. The delay depends on the number of pictures and not on time, so it is now counted in pictures.
- **Real recordings of a browser lost their last picture,** because they state its time as their end. Eleven kinds of files made with ffmpeg had not shown it. **The correction for this broke something else,** which the second review found before the commit: an MP4 that was trimmed without encoding still contains the part that was cut off, and it was taken for the end of the video. Such a video failed for good. What ffprobe marks as discarded is now left out. Checked with a video that macOS itself had trimmed.
- **Half a millisecond could still make a video fail.** Python rounds a half to the even number, and ffmpeg rounds it up. A last picture at 1024.9995 s was counted in the wrong second, and with five damaged seconds before it, the job failed for good. Both now round in the same way.
- **Lesson:** a constant that makes the known examples pass is no explanation. The question "why 30?" led to the right unit.
- **Lesson:** a measurement can be wrong itself. A sweep seemed to show pictures lost at the end of a part, and a correction for it was half built. The pictures were only looked for at a time that the test video did not have.
- **Lesson:** a correction moves a border, and everything that happens at a border has to be tried again.
- **Lesson:** two deliberate defects were not noticed. One showed a line of the correction that was not needed, and it was removed; the other one a missing test.

#### 2.12c Vectors of the text

The design is in ARCHITECTURE §6.6. Migration `0008_create_text_vectors.py` (not applied to the development database, which is still at `0004`).

- **Decided with the developer:** speech and written text get separate vectors; each different text of a video is encoded once; finished vectors are copied into the segments; long texts are divided and their mean is taken, as a first baseline; usable vectors can only be replaced by an empty result if all of the source was analysed.
- **A flaw of the first plan, found by the developer's review:** running `AnalysisStep` a second time would have noted speech, text and pictures as not available. Tried with the real code: the job even ended without an index. The step is now told which kinds are its own.
- **Tried out before the decision:** a very small vector gives the distance 0, a perfect match, without an error. Before, only zeros were known as a problem. The tokenizers of two candidate models change formulas and line breaks themselves.
- **A full memory ended a job for good at the first time.** It is tried again now, with the existing limits.
- **Left open:** the server log of PostgreSQL could contain text of a video. See the next correction.
- **Found by the independent review, and fixed:** a video whose end was cut off by a few seconds is accepted, and the service forgot that they were missing. So "nobody speaks" counted as proven, and replaced usable vectors. The seconds are now noted. And a title alone could become a piece of a long text and weigh as much as a paragraph in the mean.
- **Lesson:** "zero known missing" is only as good as what is remembered. The old code knew of the missing seconds, used them once, and dropped them.
- **Lesson:** a class that treats "everything I was not given" as missing works only as long as it is used once.
- **Lesson:** a limit can hide a check. With the limits for the length, looking at the numbers in 32 bits seemed to be useless, and a deliberate defect there was not noticed. It matters exactly at the limit, where Python would accept what the database refuses.

#### Correction after 2.12c: private text in the database log, and a worker that stopped

Two problems that were known since 2.12c, each reproduced first. Both turned out to be larger than described. The design is in ARCHITECTURE §5.5 and §6.6. No migration, and nothing was changed in the development database.

- **Private text.** Not only the results of an analysis but also titles in the backend reached PostgreSQL's log. `terse` in the bootstrap keeps the details of an error out. It does not cover the first line of an error or values inside the SQL text, so it is a second protection beside bound parameters and checked input, and no guarantee.
- **Found on the way:** a bootstrap that failed wrote a service's password into the same log, as part of the failed statement. So did a successful one, if the administrator had turned on the logging of statements. Both were seen only in throwaway databases with random passwords: none of the three real passwords is in the log of the development database, which goes back to its creation.
- **The worker.** Known was that a full memory during the publication ended it. In fact every error did that was not one of the database, and the text of the error was printed. The health check said that all was well. And an error of the database that never passes, like a query that takes too long, was repeated for ever: 200 times in 200 rounds, while the next job waited.
- **Decided:** the publication belongs to the attempt. So the same rules decide about its errors as about those of the processing: temporary or defect, with the same limits. No new mechanism was needed.
- **Not done on purpose:** a worker that ended because of its own defect is not started again by the service. That would hide the defect. The health check shows it now. A heartbeat, an automatic restart and monitoring are left for later (ARCHITECTURE §5.6).
- **Found by the independent review, and fixed:** a connection that was lost while the savepoint ended made the job fail for good. The end of a job that could never be saved, for another reason than an outage, still held up the queue. A row that the database refuses was tried three times without a word in the log about the cause. And if the log itself could not be written, Python printed the text of the error.
- **Lesson:** an error can come from the code *around* a call. What judges the errors has to stand outside of everything that can fail.
- **Lesson:** "very unlikely" was said about one cause. The question should have been what happens for *any* error at this place.
- **Lesson:** two deliberate defects were not noticed at first. One test looked at a value that is overwritten anyway, and so could not see that nothing had been undone.

#### 2.13a Asking about a job

The contract is in ARCHITECTURE §11.2, the handling of answers in §11.3. No migration, no new dependency, and nothing calls the new client yet.

- **ai-service:** `IndexJobReader` (`app/jobs/job_reader.py`) reads the state and the picture; `IndexJobIntake` now only accepts jobs. The answer to `POST` is unchanged.
- **backend:** `AiServiceJobClient` beside the client for the health checks. What both need is in one place: `AiServiceHttp` and `AiServiceResponse`.
- **Decided with the developer:** a port of its own for jobs; the new members only in the answer to `GET`; an exception for an unknown job and an empty result for a missing picture; `JobId` and `VideoId` instead of plain UUIDs, so they cannot be exchanged; HTTP/1.1.
- **Found while planning, in code that was in use since Phase 0:** a refused answer was still received to its end (ARCHITECTURE §11.3).
- **Found by the new tests, also in the old client:** a header like `Content-Length: many` left the client as Java's own exception, which quotes the header. And `"status": 1` was taken for the second value of the list.
- **Found by the independent review, and fixed:** Spring unpacks compressed answers by default. A made-up one without an end left the client as a `NullPointerException` at the read timeout. The id of the job was part of the address that Spring's metrics count, so after 100 jobs no further address would have been measured, not even that of the health check. And the test for open connections looked only at the server's side, where nothing can be seen if the server closes first.
- **Java and Python together:** the backend does not use the client yet, so a small program in the end-to-end tests runs it with the classes of the built jar against the real ai-service.
- **Deviations from the plan:** the bounded reading is part of `AiServiceResponse` and not a class of its own, because only there the checks before it cannot be left out. The log lines of the client now come from `AiServiceHttp`.
- **Checked before the commit, at the developer's request:** an answer that names a member twice is refused now, because it is not defined which of the two counts. And the open connections were traced to Java's own `HttpClient`, in every version from 11 to 27 (ARCHITECTURE §11.2). No workaround was built.
- **Lesson:** a library's defaults are part of the behaviour. Four of them mattered here: reading a body to its end, unpacking, accepting a value of another type, and taking the last of two members with the same name.
- **Lesson:** "closed" is not "stopped". What a library does when it closes something has to be looked at, or measured.

#### Correction: a stored video could be lost in a power cut

Found on 2026-12-30 while step 2.13b was planned. The storage of Phase 1 flushed a video's content but not its name, which is part of the directory. This was a documented limit; the experiments for 2.13b showed that it is not a rare one.

- **Measured:** the backend's own storage class wrote to a disk image, the image was copied without unmounting it, and the copy was opened. The video was missing every time, on ext4 and APFS, also right after the first start.
- **Fixed:** the directory is flushed before `store` returns, and so before the database transaction begins. The boundaries of the transactions did not change. If flushing fails, the upload fails and leaves nothing behind.
- **Decided with the developer:** removing the file after such a failure must never touch a file of another operation. So it is removed only if it is the same file as the temporary one, not just one with the same name.
- **Tests:** ARCHITECTURE §10.2, TESTING.md ("Video storage in tests"). That the flush itself happens cannot be seen by a normal test; it was checked in the experiment, where opening the directory without flushing it lost the video too.
- **Lesson:** a limit that is written down still has to be tried once. "Can be missing" turned out to be "is missing" for an upload just before a power cut.

#### 2.13b Taking over the thumbnail

The design is in ARCHITECTURE §11.9, the order of the jobs in §10.1. `VideoThumbnailService` decides and holds the transaction, `VideoThumbnailRepository` stores. No new dependency, and nothing in production calls the service yet. An older backend still works with the new tables, but cannot delete a video that has a picture. The migrations are not applied to the development database: they run by themselves when the new backend is started on it, which needs a separate approval.

- **Changed during planning: in the database and not as a file.** The plan was `thumbnails/<job id>.jpg`. Experiments with crashes, lost answers and two transfers at once showed that nearly every difficult case came from the file and the row having no common transaction.
- **Changed during planning: the order of the jobs.** The latest job was the one with the latest time. If the clock goes back, the old job stays the latest. `V4` lets the database number the jobs, as step 2.12b does in the ai-service.
- **Corrected in the second round of planning:** the first proposal removed the picture together with its job. A later clean-up of old jobs would have taken the picture of a video that still exists.
- **Corrected while building:** `V4` has to number two jobs with the same time so that the one with the *smaller* id is the later one, because that was the rule until then. The prototype had it the other way round.
- **Changed tests:** five tests held the old order or the list of migrations. They now ask for more than before: the latest job is also right if the clock goes back, if the times are equal and after a rollback. One of the five, in the catalog, had passed by chance in the prototype, because its result depended on random ids.
- **Found by a deliberate defect:** a replaced picture could have kept the name of its old job, and no Java test noticed. One does now.
- **Lesson:** ask what a decision costs before solving the cases that it brings along. Four safeguards for files were designed before the question was asked whether it has to be a file.
- **Lesson:** a lock only excludes those who ask for it. `FOR NO KEY UPDATE` lets a new job in, which the documentation says and an experiment showed.

#### Stage A1: less of ffmpeg for a video

The design is in ARCHITECTURE §6.2, "What ffprobe and ffmpeg may do with a video". Two new modules in the ai-service, `media_commands.py` and `ffprobe_refusals.py`. No migration, no new dependency, no new setting.

- **Found by the research:** a program that is started by the service has all rights of the service. A harmless stand-in for a decoder that was taken over could read the service's password, every file of the user and the network. A1 does not change that; it makes it less likely. Stage B has to end it.
- **Found while planning:** ffprobe decodes too. The documentation said that it did not, and nobody had looked. ffmpeg was built from its sources with a line that reports every decoder.
- **Corrected while planning:** the first list of formats left out AC-3, which worked until then, and uncompressed sound. A real video of a Sony camera has just that.
- **Decided with the developer:** a file with more than 16 streams is refused and not read in part. One version of ffprobe leaves out the rest without a word, and others report too little memory, which looked like a temporary problem.
- **Decided with the developer:** a refusal is recognized in the first look at the file, instead of opening it a second time.
- **Found by the independent review:** with its new limit, ffprobe stopped before it could state the size of a picture that is too large. Such a video was tried again as if the computer had a problem, or was called damaged. The test for this used a stand-in for ffprobe that answered as before, so it could not notice. There are now tests with real files.
- **Found by the independent review:** ffmpeg counts the filled-up size of a picture, 5952 x 5952 for one of 5948 x 5948. Videos just below the limit got no thumbnail.
- **Left for stage B, although planned for A1:** limits by the system for the processor time and the size of files. Python's way to set them is documented as unsafe in a program with threads.
- **Lesson:** "it only reads the description" was an assumption about somebody else's program. It was wrong, and could have been checked.
- **Lesson:** a limit that is applied without a word is a new defect. Sixteen of forty streams look like a complete answer.
- **Lesson:** a stand-in answers as the program did when the stand-in was written. When the way the program is called changes, its answers have to be looked at again with the real one.

#### 2.13c One backend, and no temporary files left

The first part of the plan "Files that no video refers to" (ARCHITECTURE §10.5). `VideoStorageLock` and `StorageDirectories` in `video.infrastructure`. No migration, no new dependency, no new setting.

- **Changed order, decided with the developer:** this and step 2.13d come before stage A2. The plan was ready, and A2 builds on it: leftovers would take away the disk space that A2 is to keep free.
- **Changed place:** Tomcat receives uploads in `.requests/` in the storage directory. The copies of a crash were in a directory with another name at every start, so a clean-up could not have found them.
- **No rule about the age of a file.** With the lock, and before the web server starts, no temporary file can be in use. End-to-end tests check this order in the log, for both directories.
- **The tests against the jar of the previous version:** all five new end-to-end tests fail there, and pass with this step.
- **Found by the independent review:** three older end-to-end tests started a second backend program on the storage directory of the first, and the lock refused it. The program has a directory of its own now. Only the new tests had been run until then.
- **Found by the independent review:** the order was checked for one of the two directories only.
- **Before the first start of this version, stop an older backend.** It does not know the lock, so the new one could remove the files of its uploads.
- **Not solved by this step:** a complete file without a row after a crash between storing and saving, and a deleted video whose file stays. That was step 2.13d.
- **Upgrades, moved behind step 2.13d:** Spring Boot 4.2 gives a refused permission another exception (`PermissionDeniedDataAccessException`), which two tests do not expect; PostgreSQL still refuses. TypeScript 7 is not supported by `typescript-eslint` yet.

#### 2.13d No file without a video

The second part of the plan "Files that no video refers to" (ARCHITECTURE §10.5): `VideoFiles` and the port `UnattachedFiles` in `video.application`, `JdbcUnattachedFiles` and `StorageBinding` in `video.infrastructure`, and the migration `V6`. No new dependency, no new setting, no change of the API.

- **What it does:** the database keeps a note about every file that may exist without a video. The next start works through the notes. A file goes only if its note says so for good and no video has its key.
- **Simpler than planned:** the recovery runs before the first request, and not beside the normal work. There are only a few notes, and there is no second thread to think about.
- **Added while building:** a database that already had videos trusted whichever directory was configured at the first start. Now one of the newest videos must have its file there.
- **Added while building:** the storage compares itself with the one of the start before a missing file counts as deleted.
- **Found by the independent review** (it tried the packaged backend with two disk images): the first version compared only the number of the directory. Two disks that were prepared in the same way had the same number, so the file of a deleted video could have stayed for good. Now the identifier is compared too.
- **Found by the independent review:** the start could wait for ever for a transaction that a lost connection had left behind. The wait has a limit now. The same wait is needed: without it, the start would miss the note of a deletion that is still being committed. A comment and a test say so now.
- **Found by the independent review:** the refusals did not say what to do, for example when the storage was moved without its hidden files; and two tests looked at the database a moment too early (seen once in 300 runs).
- **Checked against the version before:** its jar runs on the new schema and ignores the notes; the new version finishes them afterwards (ARCHITECTURE §10.5, "Update and going back").
- **The tests share one database between several storage directories.** The new rule refuses that. A new directory therefore empties the shared database first, and two backends at the same time have a database each.
- **Lesson:** Java reads `1-1-1-1-1` as a valid UUID. A test with damaged identifiers found it.
- **Lesson:** a stress run reported success although not one deletion had happened: the script had swallowed its own error. A run must count what it did, and somebody has to read the count.
- **Before the first start of this version on existing data:** back up the database and the storage directory together. The start runs the migrations by itself.

#### Updates of dependencies

Approved by the developer on 2026-12-30 as a change of its own, between the stages A1 and A2. `.github/dependabot.yml`, and one test. How it works and what it does not cover is in [TESTING.md](TESTING.md#updates-of-dependencies).

- **Decided with the developer:** once a month; 7 days of waiting for regular updates, 30 for major versions, none for security updates; no automatic merging; the PostgreSQL image only as a reminder and never another major version; the actions stay pinned to a commit.
- **Found:** GitHub gives no alerts for actions that are pinned to a commit, nor for container images. The regular updates have to make up for that.
- **Found:** Dependabot uses uv 0.11, and the project 0.13. Tried on a copy: the older one can read and change `uv.lock`, and the project's version accepts the result.
- **Checked** with Dependabot's own program on a copy of the repository, not only by reading: it proposes no other PostgreSQL, and it keeps the actions pinned.
- **Not covered:** the packages of the operating system, ffmpeg among them. They are evaluated with stage B.

#### Files that no video refers to: research and plan

Asked for by the developer on 2026-12-30. Research and planning only; the steps 2.13c and 2.13d built it later. The design is in ARCHITECTURE §10.5.

- **Found:** the more serious gap is in the deletion, not in the upload. If the backend is killed during the commit of a deletion, the video that the user deleted stays on the disk, and nothing says so.
- **Found:** a file without a row is not always an orphan. PostgreSQL can finish the commit of an upload after the backend was killed.
- **Found:** after a simulated power cut, the temporary name of a video that was stored successfully was there again. It would keep the content after a deletion.
- **Built since:** the lock and the temporary files, as step 2.13c. The rest was built as step 2.13d; the lines below use the numbers of that day.
- **Decided with the developer:** notes in the database instead of comparing the directory with the database; recovery only at the start; flushing the directory with every deletion; a procedure for backup and restore; the order Dependabot, A2, 2.13c, B, 2.14.
- **Asked for by the developer:** a wrong or missing storage directory must not remove a note, and a single backend must not depend on the port. The answer is an identifier and a lock, two small files.
- **Changed while planning:** first this was to be a part of step 2.18, together with the table for the ai-service. The two turned out to be separate, so there was no reason to wait. The first idea also kept a row locked while a file was deleted; with two states, no connection is held.
- **Lesson:** the lock of a file is lost if the same process opens and closes that file again. Seen only because the prototype tried it.

#### Stage A2: what is done and what is left

Compared with the code on 2026-12-30, after step 2.13c (`0c759f1`), and brought up to date when the rest was built.

| Requirement | State | Today |
|---|---|---|
| Temporary files of requests are found and removed | **done** in 2.13c | removed at the next start (ARCHITECTURE §10.5) |
| One backend for each storage directory | **done** in 2.13c | a second one does not start |
| **Limit of uploads at once** (4 to start with, a setting) | **done** | `UploadCapacity` (ARCHITECTURE §10.6) |
| **Reserve of free disk space** (5 GB to start with, a setting), also with several uploads at once | **done** | `UploadCapacity`; twice the stated size is reserved in the same step |
| **Protection against slow uploads** | **done** | `WatchedBody`, for every request with a body; a refused body is not read to its end. *Before,* 210 slow uploads blocked the whole backend in the security research |
| **Listening only on the own computer** | **done** | `server.address=127.0.0.1`; `SERVER_ADDRESS` opens it on purpose, with a warning; an empty value is refused (ARCHITECTURE §11.3) |
| **Requests for a foreign host name are refused** (DNS rebinding), by the backend and the ai-service | **done** | `AllowedHostFilter` and `TrustedHostMiddleware` (ARCHITECTURE §11.3); see "DNS rebinding" below. Vite did already |
| Limits are checked before the expensive work | **done** | `UploadCapacityFilter`, before anything of the body is read |
| The other parts of the API still answer while uploads are at their limit | **done** | `test_backend_upload_protection_e2e.py`: 1,200 stalled connections |

- Both copies of an upload are on the disk of the storage directory since step 2.13c. The reserve therefore has to count an upload **twice**, and only one disk has to be asked.
- **Found while building "only the own computer":** an empty `SERVER_ADDRESS` opened the backend to every network. The end-to-end tests had set the address themselves, so they could never have noticed what the default does; they use the default now.
- The clean-up at the start does not replace the reserve: nothing is removed while the backend runs.
- **Decided with the developer:** the values above, and that a refused upload is closed at once.
- **Decided while building:** the speed is judged for each period by itself and not as an average since the beginning, and only the time spent waiting for the client counts.
- **Found while building:** `max-swallow-size=0` alone was not enough. Tomcat still waited for the *first* piece of a body that a refused client never sent, twice as long as a pause may be. Requests without any body are in the tests now.
- **Found while building:** after a pause that was too long, Spring and Tomcat tried to read two more times, and each time took as long as the first. `WatchedBody` remembers the failure.
- **Changed for clients:** a request with a body but without `Content-Length` (chunked) is refused. Browsers always send it for a file and for a text.
- **Found by the independent review** (it attacked the packaged backend): closing the connection of an unread body turned a success into `500`. Deleting a folder with an unasked `{}` deleted it and reported an error. The answer is finished first now, and a test sends unasked bodies.
- **Found by the independent review:** a chunked body could go on for hours with one byte every 10 s, because Tomcat reads its frame without handing over anything; small requests had no limit at all; and a shorter limit for headers also cut downloads that paused. The first two are refused or limited now, the third is taken back.
- **Found by the independent review:** a helper of the end-to-end tests failed in 4 of 25 runs, because its own question could take the place that it was waiting for.
- **Known and left open:** slow downloads (ARCHITECTURE §10.6, "Limits of this protection").
- **Lesson:** a test with the harmless form of an attack passes. The first 300 refused uploads in the test had sent a few bytes, and only those without any showed the gap.

#### Stage B: videos are decoded in containers

The design, the measurements and the limits are in ARCHITECTURE §6.7. New: `app/decoding` and `infra/decoder`. No new Python dependency. The settings `FFPROBE_PROGRAM` and `FFMPEG_PROGRAM` are gone; `DECODER_IMAGE`, `DECODER_MEMORY_BYTES` and `DECODER_CPUS` are new.

- **Decided with the developer:** a new container for each run; the service controls Docker itself, only for the local development; the algorithms are tested with the ffmpeg of the computer, and security, contract and the whole service with containers.
- **Changed while building:** 3 GB of memory and not 1 GB. The largest accepted pictures failed with less, two of four formats.
- **Found while building:** `docker run`, ended in the first moments, leaves a container that appears later. Creating and starting are separate now.
- **Found by the tests:** our own check of the read-only image proved nothing, because nobody may write there anyway. Each restriction is now left out once in a test, and the check has to notice it.
- **Found by running the same tests twice:** Docker Desktop did not see a storage directory that had replaced another one. It would have hit the first job after a restored backup.
- **Found by running all tests of the pictures in containers:** a video with too many pictures was called unreadable, because the space in the container ended first.
- **Found by the independent review** (it attacked the container from inside, and Docker from outside):
  - a Docker that was away for about a minute would have failed every waiting video for good. The attempt does not count now if the container never began;
  - a container that was slow to begin was called a video that takes too long;
  - a program in the container could stop the clock that ends it, by attaching to it as a debugger, and, found in the second look, by lowering its priority. The same video would then have been tried for ever;
  - a JPEG of a few bytes that claims a gigantic size, endless lists of times, and numbers with thousands of digits were accepted;
  - Docker handed the password of a proxy into the container;
  - most of our tests of attacks proved nothing, because the attack would also have failed without the restriction. Each attack now has a control that has to succeed. It found two more attacks that were written wrongly.
- **My own mistake, found by a deliberate defect and by the reviewer:** an automatic replacement in a test file had deleted three tests, and everything was still green. Since then the names of all tests are compared before and after.
- **Explained:** the 17 tests of the pictures that failed with Debian's ffmpeg fail because it *makes* the test videos differently. It reads them correctly: all tests of the pictures and the sound pass in containers with videos of the computer. The nine failures of the first prototype came from workers that earlier failing tests had left running.
- **Lesson:** macOS checks every new program file. The first version of the test decoder wrote two small scripts for each run, which made the suites four times slower.
- **Lesson:** a limit has to be tried with the largest input that is allowed, not with a typical one.
- **Found by the last check before the commit (2027-01-01):** measuring memory for each step showed that it grew with the length of the video. Ten minutes without a cut needed 1.8 GB, and a square video was killed at the limit of 3 GB. The limit had been tried with the largest picture and not with the longest part, so the lesson above holds for *every* dimension of the input. Fixed with a filter graph of its own for the cuts; a test runs 150 s without a cut in 256 MB. What processing uses is in ARCHITECTURE §6.7.
- **Found by running the command of CI itself:** the tests of the whole service left their jobs in the shared test database, and a test of another file counted them. All suites had been green, because they had been started in parts. **Lesson:** parts are fine while working, but before a commit the tests have to run once in the way CI runs them.
- **Found by running everything twice:** in the second round, one of 647 tests in containers failed. It was not repeated until it was green, but followed: Docker's own list said that the container had ended after 0.06 s, while its program hung until the time limit, and our code blamed the video for good. The question "has it begun?" had one answer for three cases: running, ended, and no answer from Docker. It is now "what is it doing?" (ARCHITECTURE §6.7). The cause in Docker is unknown, so the tests use a stand-in for Docker's program that hangs on purpose. In the final runs on macOS it hung once more, this time in the check at the start, where no video is involved and the service only refuses to start (1 of 1,712 tests; the next round was green). **Lesson:** a test that fails once in thousands of runs is a finding. And a question with yes or no hides the case "nobody knows". The independent review of the fix found one more way to an attempt that never counts: a thumbnail run that was started with almost no time left.
- **Found by the first run on GitHub (2027-01-02, `c135a58`, CI red):** two causes that had nothing to do with each other.
  - *One of 1,711 tests of the ai-service failed, in the same way in all three runs of that day.* Without its server, `docker info` of Docker 28.0.4 (GitHub's computers) ends with success and reports 0 bytes of memory; 28.5.2 and later fail. So the service would have refused to start with "less memory" and not with "Docker does not answer". No video was ever at risk. The service now reads the error in the answer, and a test uses a stand-in that answers like 28.0.4. **Lesson:** the Ubuntu container had Ubuntu's system and another version of Docker's client. A copy of CI has to copy the versions of the tools too; the recipe in TESTING.md now does.
  - *The job `decoder` was ended after 20 minutes.* Downloading ffmpeg from Ubuntu's servers had taken 17 of them (16 to 34 seconds in the other runs), and the tests were cut off after two minutes, without a failure. In the two other runs of that day the job passed. The download now has a time limit and three attempts (`.github/scripts/install-ffmpeg.sh`), and the job `ai-service` may last 30 minutes, because its tests alone take 10 to 13. **Lesson:** whatever needs the network gets a time limit of its own, otherwise it uses up the time of the whole job.

#### DNS rebinding: what was tried

A website can let its own name point to `127.0.0.1` after its page was loaded. To the browser, the local service then belongs to that website. Tried on 2026-12-30 with throwaway services, a hostile page and Playwright's Chromium 161. The table shows the state **before** the protection was built. Afterwards every request of the last line got `400` from both services, and the other lines did not change.

| Who asks | Backend | ai-service | Vite (development and preview) |
|---|---|---|---|
| An ordinary hostile website | reading: the browser hides the answer (no CORS headers). Changing: refused (`CrossSiteRequestFilter`, or the browser's question beforehand) | the same: adding a job fails at the browser's question beforehand | reading and deleting fail |
| Rebinding, with Chromium's own protection (Local Network Access) | stopped by the browser | stopped by the browser | stopped by the browser |
| **Rebinding, without that protection** | **reading works: the list of videos and the videos themselves.** Changing is refused with `403` | **reading works, and so does adding a job** | refused with `403`, because of the foreign name |

- **Three separate things:** *CORS* decides whether another website may read an answer; the backend sends no such headers, which is right. *CSRF* is a change on behalf of the user; `CrossSiteRequestFilter` stops it, also with rebinding, because the browser sends `Origin` but no `Sec-Fetch-Site` for such a page. *Rebinding* makes the hostile page the same origin, so neither rule applies to reading. Only the name in `Host` gives it away.
- **Built:** one small filter in the backend, and in the ai-service the middleware that Starlette already brings. *Not chosen:* Spring Security has the same check, but would bring a whole system for logins; it is worth another look when there are users.
- **Found while building:** Tomcat answered an empty `Host`, and a request of HTTP/1.0 without any. Starlette's middleware redirects `example.org` to `www.example.org` if only the latter is allowed; that is switched off.
- **Found by the independent review, older than this step:** a refused upload was first received completely, up to 1 GB, and only then answered. The refusal went to the error page, and on the way there Spring received the body. Any website could trigger it through `CrossSiteRequestFilter`. *The first correction* let both filters answer by themselves; the second review showed the same through `/WEB-INF/x`, a path that Tomcat refuses before any filter. *Now* the multipart resolver ignores the error page, which is the one place that all these ways share. A test sends only the beginning of an upload and expects the answer.
- **Lesson:** correct the cause and not the place where it was seen. The correction of the cause was also the smaller one.
- **Tests that had to change:** MockMvc and Starlette's `TestClient` do not send one of our names by themselves. They do now; the check was not loosened for them.
- **The browser's protection is no replacement:** it is new, asks the user, and not every browser has it.
- **Lesson:** Playwright answers the browser's question beforehand (preflight) itself when a page's requests are intercepted. A first run therefore showed an attack that does not exist. The hostile page has to come from a real server.

#### Upload security review

Requested by the developer on 2026-12-27, before the worker starts to open uploaded files. Made-up attacks were sent to the backend jar with a throwaway database and storage.

- **Held:** programs, archives, scripts, HTML, SVG, PDF and Matroska files named `.mp4`; empty, oversized and cut-off uploads; path traversal and shell characters in the file name; SQL and HTML in the title. Refused uploads left no file. A file with a valid MP4 start and hidden HTML is accepted, as designed (ARCHITECTURE §10.3), and is served only as `video/mp4` with `nosniff`.
- **Found and fixed: another website could upload a video** through the user's browser. Fixed with `CrossSiteRequestFilter` (ARCHITECTURE §11.3). In a real browser the attack got `201` before the fix and `403` after it.
- **Still open:** a file built to attack the decoder matters from step 2.7 on, which must limit the time, the network and the files that `ffprobe` and `ffmpeg` can use. There is no limit on the number of uploads (ARCHITECTURE §17.7).
- **Lesson:** a service that listens only on the local computer is still reachable by every page open in the browser on that computer.

---

## Product direction (recorded 2026-12-22)

A cross-phase entry, not a phase. The long-term product vision was written down so that later work has one agreed reference, and was approved as documentation on 2026-12-22. It was recorded while Phase 1 was in progress and **changed nothing in Phase 1**: no code, migration, dependency, API contract or configuration.

**Where it lives:**
- [PRODUCT.md](PRODUCT.md) (new): vision, capability status, user experience and use cases UC-01 to UC-18. It is the source of truth for user-facing requirements.
- [ARCHITECTURE.md, Section 17](ARCHITECTURE.md#17-long-term-direction) (new): the engineering implications, candidate metrics, and the differences from earlier sections. It refers to PRODUCT.md and does not redefine the requirements.
- ARCHITECTURE.md, Section 16: open decisions 11 to 21 (appended; 1 to 10 unchanged).
- *Added on 2027-01-01, documentation only:* ARCHITECTURE.md, Section 17.12, the milestone "production readiness and scalability" with a first beta of 50 users, and open decision 30. Until then, its parts stood in different sections, and the number of users nowhere.
- [TESTING.md](TESTING.md): a short section stating that no AI evaluation exists yet.

### Decisions and their reasons

| Decision | Why |
|----------|-----|
| **Future requirements are recorded separately from current work.** Each capability carries a status: implemented, approved, future or deferred. | A vision written next to a plan is easily read as a plan. Explicit labels keep the approved phases the only source of what gets built. |
| **Scope discipline: Phase 1 stays upload, catalog and playback.** No deferred capability is assigned to a phase, and the roadmap is not renumbered or reordered. | A phase whose scope grows never ends, and its exit criterion stops meaning anything. Assigning work to a phase is a separate, approved decision. |
| **English baseline before Hebrew.** Approved as product direction; recorded under "Decided" in ARCHITECTURE 16. Earlier documents named no language. | One language gives one set of models and one evaluation set, so the first baseline is clean and comparable. Models differ a lot between the two languages, so Hebrew is chosen by measurement, not by assumption. |
| **External sources, YouTube included, are deferred.** No downloader, no scraping, no source-specific tables or dependencies now. | Playing or embedding a video does not permit downloading or analysing it. Direct upload of files the user may use exercises the whole pipeline without legal or platform risk. |
| **Local web application before public deployment.** No cloud provider is chosen. | The product must be proven on one machine first. Public exposure needs accounts, access control, quotas, deletion and monitoring, none of which exist yet. |
| **Learning features are optional, and deferred until retrieval and grounding are validated.** | A question, its reference answer and the feedback all cite video evidence. If retrieval is wrong, assessment teaches wrong things with confidence. |
| **Reproducible evaluation before a custom neural network.** | Without a measured baseline there is nothing to beat and no way to know what to train. This is the existing rule of ARCHITECTURE 9.1. The alternative that the model's task should follow from a failure analysis of the baseline is recorded as an open decision; Phase 6 stays as planned (see below). |
| **Only authorized or properly licensed content is used for training.** Public availability is not permission. | Legal and ethical exposure, and reproducibility: a dataset whose licence is recorded can be shared and re-run. |
| **Direction: agents only where they show a measurable benefit.** | Agentic orchestration adds cost, latency and unpredictability, and a fixed retrieve-then-generate pipeline is the natural reference. Recorded as an open decision; Phase 5 stays as planned (see below). |
| **The roadmap is preserved, Phases 5 and 6 included.** Alternatives are recorded as open decisions and evaluated before the implementation of the relevant phase. | A plan should change on evidence. The evidence (a working baseline, measured failures) does not exist yet. |
| **One product document, not two.** Use cases live in PRODUCT.md with the vision. | The use cases refer to the status labels and the user-facing states on almost every line. Two files would duplicate them or cross-link constantly. |

### Differences found and how they were handled

Recording the direction exposed places where it and the approved architecture did not fully agree. All ten are listed in ARCHITECTURE 17.10. None was resolved by editing an approved section.

- **Phases 5 and 6 stay as planned.** The alternatives (a comparison with a fixed pipeline before agentic retrieval; a custom-model task chosen by failure analysis) are open decisions 11 and 12.
- **English first** was approved, and resolves row 8.
- **Phases 2, 3 and 5:** some use-case scenarios ask for behaviour the approved design does not define, such as an explicit "not enough evidence" reply (row 9). They are designed when the steps of those phases are planned.
- The rest concern capabilities without a phase and stay open.

Corrections made with the same approval:

- The status block at the top of ARCHITECTURE.md said "Nothing in this document is implemented yet". It now states what is committed and green in CI (Phase 0 and steps 1.1 to 1.7), what remains of Phase 1, and what is not started.
- A status note was added under the phase table of ARCHITECTURE 15 for Phase 0. The row itself was not changed.
- PRODUCT.md was added to the documentation map in AGENTS.md. No other instruction there changed.
- README.md was left as it is. A full public-facing update is deferred until the project is sufficiently complete.

### Lesson

- **Write down what a document is not.** The direction was requested as documentation only, with a warning against treating it as scope. The safeguard that works is in the text itself: a status line at the top of each new part, a label on every capability, and a table of differences in place of silent edits to approved sections.
