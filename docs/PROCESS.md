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
| No branch protection yet | README | Configure required status checks on GitHub (manual) |
| Action SHAs are updated manually (no Dependabot) | README | Periodically, or by adding Dependabot with approval |
| Default database host differs: backend `localhost`, ai-service `127.0.0.1` | ARCHITECTURE §13.1 | When the backend gets the same multi-address concern, or when the services are containerized |
| The services are not containerized yet (no Dockerfiles). In containers, `DB_HOST`, `DB_PORT` and `AI_SERVICE_BASE_URL` must be set. | ARCHITECTURE §13.1 | When the services move into Compose |
| No linter, formatter or type checker chosen yet (Python and Java) | ARCHITECTURE §16, item 10 | Before the codebase grows; then add them to CI |
| ARCHITECTURE §15 still describes Phase 0 as "Compose with PostgreSQL + pgvector" only | — | Update the row to match the actual scope, with approval. **2026-12-22: handled.** A status note was added under the table; the row and its approved scope were left unchanged, as decided. |

### Next

**Phase 1** (ARCHITECTURE §15):
- backend video upload and catalog, with file storage in the `core` schema;
- the ingestion job, committed as `PENDING` together with the video;
- a content endpoint with HTTP Range support, so a video can be played and seeked in the browser.

## Phase 1 — Video upload, catalog and playback (in progress)

The full summary, decisions and lessons are written when the phase ends. This log records each approved step.

### Steps

| Step | Status | Summary |
|------|--------|---------|
| 1.1 Flyway migrations | done (`12676e5`) | `V1__create_videos.sql`, `V2__create_ingestion_jobs.sql`: NOT NULL, named CHECK/UNIQUE/FK constraints, two job indexes, `REVOKE ALL FROM PUBLIC`. `CoreSchemaMigrationTest` (58 tests) covers every constraint, the indexes and the privileges of both roles. Backend suite: 162 tests, 1 skipped, on macOS and in Ubuntu 24.04. |
| 1.2 Domain model | done (`4a6f684`) | `video.domain`: `Video`, `VideoId`, `VideoTitle`, `StorageKey`, `VideoFormat`, `VideoStatus`, `VideoRepository`. `ingestion.domain`: `IngestionJob`, `JobId`, `JobStatus`, `IngestionJobRepository`. Immutable records, no framework imports (guarded by `DomainIndependenceTest`), transition tables from ARCHITECTURE §5.2. `DomainSchemaAlignmentTest` checks the domain against the schema in both directions. A review round (own re-read plus an independent reviewer) led to fixes: storage key tied to the video id, visible-character title rule, `submittedAt` rule for submitted jobs, stricter alignment and independence tests, dead `isFinal`/`matches` removed, repository paging contract. A second independent review led to: valid-Unicode rules for `title` and `last_error` (NUL rejected by PostgreSQL, unpaired surrogates silently turned into `?` by the driver, both verified), enum-mapping cases moved out of the alignment test, missing alignment cases added. |
| 1.3 JPA persistence | done (`c7d3bd2`) | `VideoJpaEntity`/`IngestionJobJpaEntity` (enums as text), `VideoMapper`/`IngestionJobMapper` (microsecond truncation, unknown stored values are data errors), `JpaVideoRepository`/`JpaIngestionJobRepository` on `EntityManager.persist` + `flush`, `REQUIRED` transactions. Tests: mapper unit tests; Testcontainers tests for round trip, duplicate ids (no overwrite), paging order with ties, latest job, FK, video + job in one transaction, errors raised before commit, schema validation. An independent review led to: `nullable = false` on NOT NULL columns, `getResultList` instead of unclosed result streams, documented rollback-only and read-only behaviour (both tested), plain-SQL checks of stored values in UTC, a 2000-code-point `last_error` round trip, cleanup after each test, and one weak test removed. Before closing: a page-size cap (`VideoRepository.MAX_PAGE_SIZE` = 100) with boundary tests. Backend suite: 353 tests, 1 skipped, on macOS and in Ubuntu 24.04. |
| 1.4 Local video file storage | done (`569f29a`) | `VideoFileStorage` port in `video.application` (it returns Spring's `Resource`, for Range support later), `LocalVideoFileStorage` + `VideoStorageProperties` (`VIDEO_STORAGE_DIR`). Streaming through a fixed buffer, size limit reading at most one byte past it, fsync, publish by hard link (no overwrite, no visible partial file), cleanup of only its own temporary file, startup checks (no symbolic-link subdirectories, a real cross-directory hard link). Spring tests get a fresh temporary storage directory via `src/test/resources/config/application.properties` (guarded by a test); the E2E backend gets one via `VIDEO_STORAGE_DIR`. An independent review led to: `VideoContentReadException` for a failing input stream, exact limits in the Javadoc (a leftover hard link keeps a deleted video's data; fsync wording), tests for "removes only its own temporary file" and a failing link. Deliberate-defect check: 13 defects, 12 caught by failing tests; the one left (probe linking inside one directory) cannot be detected on a single filesystem. A loosened size check made the suite hang, so the storage tests now have a time limit. Backend suite: 403 tests, 1 skipped on macOS, 3 skipped in Ubuntu 24.04 (the two permission tests are skipped as root); E2E: 4 passed. |
| 1.5 Upload validation | done (`b5bf744`) | `VideoUploadValidator`, `VideoFormatDetector` (`Mp4Signature`, `WebmSignature`), `ValidatedVideoUpload`, `VideoUploadRejectedException` in `video.application`; `VideoUploadProperties` + `VideoUploadConfiguration` (`VIDEO_MAX_UPLOAD_SIZE`, multipart limits derived from it). Strict declared/detected type match and an MP4 major-brand allow-list, documented as MVP policy (ARCHITECTURE 10.3). Header fixtures are the first bytes of real ffmpeg files. Tests: valid headers, fakes, every truncation, single-byte corruption and random mutation of valid headers, partial reads, reading to EOF, stream ownership, read errors, the validator's output stored by the real storage. Deliberate-defect check: 17 defects, 14 caught at first; two survivors showed tests that rejected input for a different reason (a child ID longer than 4 bytes, a well-formed non-header first element) and got targeted tests; the third (reading the box size as signed) is equivalent, since every such size is beyond the prefix. An independent review (no critical or high findings) led to: exact Javadoc on the multipart auto-configuration, trimming only space and tab in the declared type, a `toString` without the title, an honest name for the size test, tests for an empty `VIDEO_MAX_UPLOAD_SIZE`, a slow short stream and corrupted type, brand and DocType bytes. Backend suite: 552 tests, 1 skipped on macOS, 3 skipped in Ubuntu 24.04. **Step 1.6 must** pass `VIDEO_MAX_UPLOAD_SIZE` to `VideoFileStorage.store` (the validator does not check size). **Step 1.7 must** test the multipart limits over real HTTP: a large request, a large text field, and cleanup of the container's temporary files. |
| 1.6 Upload video service | done (`b1ce9c8`) | `UploadVideoService` (application layer, plain Java), `UploadedVideo`, `VideoUploadOutcomeUnknownException`; `UploadVideoServiceConfiguration` (passes `VIDEO_MAX_UPLOAD_SIZE` to `store`); `TimeConfiguration` (UTC `Clock` ticking in microseconds). Flow and failure table in ARCHITECTURE 10.4: validate and store with no transaction or connection, then both rows in one new transaction with explicit `getTransaction`/`commit`/`rollback` (chosen over `TransactionTemplate`, with approval, so a failure before COMMIT can be told from one during commit). Guards: no outer transaction (checked before reading input, and `isNewTransaction` after begin), rollback-only checked before commit (Spring 7.0.12's commit of a locally marked status rolls back without throwing, checked in the bytecode). The file is deleted only when this upload stored it and nothing can be committed: before begin, or after a successful rollback. Any failure once commit is called, `UnexpectedRollbackException` included, is an unknown outcome: the file is kept. Tests: Testcontainers integration tests that wrap one real collaborator per test (failing inserts, commit that commits then throws, local and global rollback-only, failing rollback and delete, clock failure, existing file, no transaction or Hikari connection during the write, call inside a transaction, eight concurrent uploads, exact size and bytes), the real Spring bean, unit tests for a joined status and `Error`s, a wiring test for the limit. An independent review (no critical or high findings) led to: compensation helpers that also catch `Error`, a log entry for an `Error` from commit, stricter assertions in the local rollback-only test. Own re-read: a failed rollback no longer counts as proof that nothing was committed (the file is now kept). Deliberate-defect check: 22 defects, all caught; removing the commit first made the suite hang (pool exhausted), so the test class now has a 2-second connection timeout. Backend suite: 587 tests, 1 skipped on macOS, 3 skipped in Ubuntu 24.04. |
| 1.7 Upload API | done (`4436a6b`) | `POST /api/v1/videos` (`VideoUploadController`, `UploadRequestParts`, `UploadVideoResponse`, `VideoApiExceptionHandler` in `video.api`; `ApiProblem`, `GlobalExceptionHandler`, `MultipartFailures`, `ServerErrorLog`, `ProblemErrorController` in `shared.api`). `201 Created` + `Location` (changed from the planned `202`, with approval; the `Location` URL is `404` until step 1.8). Strict request shape from `getParts()`: exactly one `title` field and one `file` part, no query or path parameters. Every error handled by the application is an RFC 9457 problem with a stable `code`, a fixed text and `instance` = route template or `about:blank`; mapping table in ARCHITECTURE 11.5. Multipart failures are the client's only on evidence (no usable boundary; Tomcat's `MalformedStreamException` or `BadRequestException` in the cause chain), never by message; an unwritable temporary directory is `500 UPLOAD_FAILED`. 5xx logs carry the code, route template and exception class names (at most 5). Spring Boot's `/error` page (JSON with the path) is replaced by a problem. Tests: MockMvc (shape, response, stream handling, every failure, no marker in body or log), real HTTP through embedded Tomcat (each size limit alone with a control, part count and header limits, malformed bodies, invalid chunked encoding, client disconnect, unwritable temporary directory on both failure paths, no leftover rows, files or Tomcat temporary files), unit tests for the classification, the log and the error page, and an E2E upload to the packaged jar. Two independent reviews: the first found one high issue (a client disconnect or bad chunked body reached the controller as a raw `IOException`, was logged as `INTERNAL_ERROR` and answered by Boot's `/error` with the path; the test that should have caught it asserted nothing), fixed with the classification in the controller and the problem error page; the second found no critical or high issues, and its medium and low findings were fixed or documented. Deliberate-defect check: 50 defects, all caught (the earlier rounds found the untested server-side multipart branch, the untested log depth, and an empty quoted boundary misreported as a server error). Backend suite: 660 tests, 1 skipped on macOS; 5 skipped in Ubuntu 24.04 as root (the two temporary-directory tests need a non-root user and pass in Ubuntu as uid 1000). E2E 6/6 on macOS and Linux. Manual smoke test (2026-12-22, by the developer with Postman): the packaged jar ran against a throwaway PostgreSQL container with random credentials and a temporary storage directory, never the development database or storage. A real 571,346,576-byte WebM was answered `201` in 2.37 s; the video row (`UPLOADED`, `video/webm`, exact size) and its job row (`PENDING`, 0 attempts, same commit timestamp) were correct; the stored file's size and SHA-256 matched the original; `.incoming` and Tomcat's temporary directory were empty. 14 invalid requests (missing, extra and duplicate parts, blank and over-long titles, wrong, mismatched and unrecognized types, an empty file, a query parameter, a JSON body, `GET`, an unknown path) each got the expected status and `code` and stored nothing. The log had no error, exception or credential. Not checked by hand: a file over the size limit. Not done (open): `X-Request-ID`, authentication and rate limiting (the API must stay on a trusted network). |
| 1.8 Catalog API | implemented, not committed | `GET /api/v1/videos` and `GET /api/v1/videos/{id}` (ARCHITECTURE 11.6). `VideoCatalogService`, `VideoPageRequest`, `VideoPage`, `VideoDetails`, `VideoNotFoundException` in `video.application`; `VideoCatalogController`, `VideoCatalogParameters`, `VideoCatalogExceptionHandler`, `VideoRoutes` and four response records in `video.api`; `DatabaseFailures` in `shared.api`; `VideoCatalogConfiguration`. `VideoUploadController` now takes its route and `Location` from `VideoRoutes` (no behaviour change). Approved decisions: offset pagination (default 20, max 100, offset at most 10,000), unknown parameters rejected, relative `playbackUrl` returned now (it answers `404` until 1.9), `durationMs: null` present, no index and no migration. One read-only `REPEATABLE READ` transaction per call, checked on PostgreSQL. Deviations from the plan: one `VideoCatalogParameters` class instead of two; a corrupted stored row is `500 DATABASE_FAILED`, not `INTERNAL_ERROR`, because the repository translates the mapper's exception. Tests after the final review points below: backend 1012 (1 skipped) on macOS and in Ubuntu 24.04 as a normal user; ai-service 77; E2E 9 (3 new) on both; the credential scan of the test reports is clean. (Earlier in the step: 976 before the independent review's fixes, also as root with 5 skipped; 980 after them.) Independent review: no critical or high finding; test gaps fixed (a HEAD test that could not fail, an `Error` from a query, a transaction that cannot start, an over-exact SQLSTATE assertion). Final review points from the developer, done before the commit: (1) Hibernate's error log, which printed database messages with row values, is switched off with `hibernate.jdbc.log.errors=false` only, and `ServerErrorLog` now prints the SQLSTATE; (2) a percent-encoded id is accepted when it decodes to a canonical UUID, with tests for double encoding, encoded separators, malformed encodings and path parameters, and no URL parsing of our own; (3) a transaction that cannot start is `503` only with a connectivity cause, otherwise `500`; (4) the upload endpoint now uses the same `DatabaseFailures` classification, which changes two of its answers (ARCHITECTURE 11.6). Deliberate defects, **not a complete round**: 76 are prepared in the script; 57 were run in three rounds (transaction and service rules; security, error mapping, paging limits and input rules; then the classification, logging and UUID rules after the final fixes) and all are caught, one of them (offset limit 10,001 accepted) only after a test for 137 × 73 was added; one more was run and caught before the code it changed was rewritten. **19 were not run:** `offset_limit_exclusive`, `page_guard_removed`, `default_size_changed`, `total_pages_plus_one`, `ten_digits`, `signed_numbers`, `unicode_digits`, `empty_value_is_default`, `split_drops_trailing`, `not_found_as_200_null`, `client_error_logged_with_query`, `handler_unscoped_order_low`, `dbf_unbounded` (it would loop forever on the cause-cycle test), `playback_absolute_from_host`, `playback_missing`, `created_at_local`, `duration_zero_for_null`, `page_and_size_swapped`, `produces_removed_list`. Tests exist for most of these rules, but whether they would catch the defect is unproven. Still logged, by the connection pool and not by Hibernate: the driver's message for a broken connection (ARCHITECTURE 11.6). **Manual smoke test (2026-12-22, by the developer in Postman):** an isolated environment (a throwaway PostgreSQL container with in-memory data on port 5440, a temporary storage directory, the packaged jar on `127.0.0.1:8091`); upload, list, details, pagination and the negative requests all answered as expected. Checked afterwards, read-only: 2 videos and 2 `PENDING` jobs (no attempts, no error), one job per video; 2 stored files whose SHA-256 equals the original 571,346,576-byte WebM (`3282…aef2ff`), each storage key matching its video id; nothing in `.incoming` and nothing in Tomcat's temporary directory, so the rejected requests left no row and no file; the backend log (54 lines) had no `ERROR`, no stack trace, no SQL, no title, no storage key and none of the three passwords, and its only `WARN` was the pool's clock-leap notice. Which negative requests were sent was not recorded by the server (there is no access log); that they were answered correctly is the developer's observation. The environment was then stopped (the backend by PID, the container removed) and its directory deleted. |

**Work outside the numbered steps:**

- **2026-12-22, readability refactor of step 1.6 (`5080383`).** Done between steps 1.6 and 1.7, after a review of how the recent code reads. No behaviour change: one private method of `UploadVideoService` was renamed (`beginAndWriteRows`) and its comments shortened; the test fixtures that several upload tests repeated moved into one `TestVideoContent`. Seven files, committed separately from step 1.7 so that each commit has one purpose.

### Development database

- **2026-12-22: V1 and V2 applied to the local development database (approved by the user).**
  - **Checked first (read-only session):** the container is the `visual-memory` Compose project from `infra/`, on port 5434. Flyway's history table existed but was empty, there were no other objects in `core` or `retrieval`, and there was no data.
  - **Backup:** `pg_dump -Fc` to `data/backups/visual_memory-before-V1-V2-20261222-002236.dump` (git-ignored), checked with `pg_restore --list`.
  - **Run:** the backend jar ran on port 8091 with only `BACKEND_DB_PASSWORD` in its environment. Flyway applied V1 and V2 as `backend_app`; liveness, readiness and db were `UP`.
  - **Verified afterwards:** both tables and their indexes are in `core`, owned by `backend_app`; `ai_app` has no `USAGE` on `core`; `PUBLIC` has no grants; the tables are empty; `retrieval` is unchanged. No clean, repair or data change. The process was stopped by its PID, and its log contained none of the three passwords.

### Lessons so far

- **Flyway needs two pooled connections at start-up.** A test that wanted a pool of one, to prove which connection a statement runs on, could not start its context. The pool now starts with two and is shrunk at runtime (step 1.8).
- **A cleanup failure can replace the failure that mattered.** With `TransactionTemplate`, a query that failed on a terminated connection surfaced as the rollback's "connection is closed" error, which has no SQLSTATE, so an outage looked like an internal error. The catalog service manages its transaction itself and attaches the rollback failure as suppressed. It was found only by killing a real connection between two queries; the unit tests with fakes had passed.
- **An exact limit needs a value exactly one past it, on every path to it.** The offset limit was tested with `10001 × 1`, which a separate guard on the page number already rejects, so loosening the product check to 10,001 broke no test. Only a factor pair of 10,001 (137 × 73) reaches that check alone.
- **A subprocess timeout does not end a run whose grandchildren hold the output pipe.** The deliberate-defect script's 15-minute limit did not fire when a defect leaked database connections and the forked test JVM kept running; the run was noticed stuck and the test process stopped by PID. Test classes over real HTTP now use a short pool timeout so that such a defect fails in minutes.
- **Prepare as many deliberate defects as were agreed.** About 20 were planned and 70 were written, which turned a 20-minute check into more than an hour; the developer had to ask why it took so long.
- **Another library may log what the code carefully does not.** The error handlers log class names only, but Hibernate logged each database error's message itself, and PostgreSQL's messages quote the row. The review found it by reading; the tests had only checked the handlers' own lines. The fix was the library's own narrow switch (`hibernate.jdbc.log.errors`), found in its class file, not a logger level; a first test then showed that the connection pool logs broken connections too.
- **A wrapper exception says where a failure happened, not what it was.** `CannotCreateTransactionException` wraps every failure to begin a transaction. Treating the wrapper as "database unavailable" would answer `503` forever for a configuration error; the causes (connection exception types, SQLSTATE) decide.
- **Several commits can come out of one working tree without rewinding it.** Three changes were uncommitted at once and overlapped in the same documentation files: the refactor, step 1.7, and the product direction. A snapshot of the files was taken before the third change started, and a patch from `HEAD` to that snapshot was staged with `git apply --cached`, which changes only the index. The working tree was never reversed and re-applied. The staging was checked first on a temporary index (`GIT_INDEX_FILE`): the staged blobs had to be byte-identical to the snapshot. The patches were kept outside the repository.
- **Work that is not a numbered step still belongs in this log.** The refactor above and the lesson before this one were both missing here until the developer asked. The log was updated at the end of each step, so anything done between steps, or while preparing commits, had no moment at which it would be written. Such work now gets an entry under "Work outside the numbered steps" when it happens.
- **A servlet container can answer a request that the framework still processes.** When Tomcat cannot read a body (client disconnect, invalid chunked encoding) it records an error on the request; Spring 7.0 then only logs its own multipart failure and calls the controller anyway, and after the controller Tomcat still forwards to the error page. The failure surfaced as a raw `IOException` in the controller, and the response came from Boot's `/error`. Found by the independent review with a real Tomcat, confirmed in `DispatcherServlet.checkMultipart`.
- **A test that sends and closes, then asserts, can assert before the server has done anything.** The first disconnect test passed whatever the server did. It now waits for a request listener to report that very request finished (counted by a test header, so another test's late notice cannot satisfy it).
- **Two libraries can parse the same header differently.** Spring keeps the quotes of `boundary=""`, Tomcat reads it as empty; the classification read it Spring's way and called a client error a server failure. Found by a surviving deliberate defect.
- **A limit test must show which limit answered.** The service checks the file size too, with the same status and code, so the container's 413 is told apart by `instance: about:blank` (no route matched yet). Without it, the HTTP test could not tell which limit answered (found by the second review).
- **One deliberate-defect run at a time.** Two runs started by accident shared the copy directory and the results file; the BASELINE then reported 0 tests. The script now takes a lock and stops when the BASELINE does not pass.
- **A test skipped as root is not run in the root Linux container.** The temporary-directory tests are skipped there; they were run in the same image as a normal user, and CI's skip count shows it runs as a normal user.

- **Run the deliberate-defect script on an unchanged copy first.** The first round reported every defect as caught by the same four tests: the scratch copy lacked `infra/`, so no test context could start. A baseline run, which must pass, now comes before the defects.
- **An exception type is not proof of what the database did.** A commit can fail after the data was committed (lost reply, failing after-commit callback), and Spring's commit of a locally rollback-only status rolls back without any exception. The upload service therefore checks rollback-only itself and keeps the file whenever the commit outcome is not proven.
- **A leaked transaction makes a suite hang, not fail.** Without a commit, every test kept a pooled connection until the pool was empty, and each later test waited 30 seconds for one. A short connection timeout in the test class turns this into a quick failure.

- **A test can pass for the wrong reason.** Two tests rejected malformed EBML input, but the input already failed at an earlier check, so the rule they were named after was never reached. The deliberate-defect check exposed both. A negative test needs input that is valid in every way except the one rule under test.
- **`SequenceInputStream` closes each inner stream when it reaches its end,** not only on `close()`. An experiment and the JDK source showed it. Joining a prefix with the caller's stream would therefore have closed a stream the caller owns. A small wrapper that ignores `close()` keeps the ownership contract.
- **Compatible brands are not a format signal.** A real M4A (audio) file lists `isom` among its compatible brands, so accepting MP4 files by compatible brand would let audio files through. Generating real files with ffmpeg settled this faster than reading summaries of the ISO specification, which is not freely available.

- **`ATOMIC_MOVE` overwrites.** A probe on macOS and Ubuntu showed that `Files.move(..., ATOMIC_MOVE)` silently replaces an existing target, while `Files.createLink` fails with `FileAlreadyExistsException` (also when a symbolic link, even a dangling one, holds the name). The original step 1.4 plan used `ATOMIC_MOVE` and would have broken the no-overwrite rule. Check the exact semantics of a file operation before relying on it.
- **A default relative path is resolved from wherever the process starts.** The E2E tests start the backend jar from `ai-service/`, so the default `../data/storage` would have pointed at the real development directory. Every test that starts the application now sets its own temporary storage directory, and a test guards it.
- **A defect that hangs is not caught, it is only noticed.** A loosened size check made the storage code loop forever, and the test run never ended. A class-level `@Timeout` in a separate thread turns this into a failure: in the same thread, a busy loop ignores the interruption.
- **Check that a deliberate defect compiles.** One "caught" defect in the first round was really a compile error (it removed the only call that threw the caught exception). The script now reports compile errors separately.
- **A hard link is a second name for the same data.** If the temporary name is left behind after publishing, deleting the stored file does not free the space. The independent reviewer caught a Javadoc that called the leftover harmless.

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

## Product direction (recorded 2026-12-22)

A cross-phase entry, not a phase. The long-term product vision was written down so that later work has one agreed reference, and was approved as documentation on 2026-12-22. It was recorded while Phase 1 was in progress and **changed nothing in Phase 1**: no code, migration, dependency, API contract or configuration.

**Where it lives:**
- [PRODUCT.md](PRODUCT.md) (new): vision, capability status, user experience and use cases UC-01 to UC-18. It is the source of truth for user-facing requirements.
- [ARCHITECTURE.md, Section 17](ARCHITECTURE.md#17-long-term-direction) (new): the engineering implications, candidate metrics, and the differences from earlier sections. It refers to PRODUCT.md and does not redefine the requirements.
- ARCHITECTURE.md, Section 16: open decisions 11 to 21 (appended; 1 to 10 unchanged).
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
