# Running the Tests

All test suites are self-contained. They never use the development database or the repository's `.env`. Every run that needs PostgreSQL starts a throwaway Testcontainers database (`pgvector/pgvector:0.8.2-pg17`) with random credentials that exist only for that run. Each is initialized with the role and schema bootstrap of `infra/postgres/bootstrap`. The Python suites also run `infra/postgres/init`, which enables the `vector` extension; the backend's tests do not, and no backend migration uses it. No secrets have to be provided, locally or in CI.

## Requirements

| Tool | Needed for | Notes |
|------|------------|-------|
| Docker (daemon running, reachable by the current user) | backend integration tests, ai-service integration and E2E tests | Testcontainers pulls the pinned image on first use |
| Java 21 | backend tests, E2E | Maven itself comes from the wrapper (`./mvnw`) |
| `unzip` | the first `./mvnw` run on a machine | Without it the wrapper downloads the `.tar.gz`, which does not match the pinned checksum of the `.zip`, and stops with "Failed to validate Maven distribution SHA-256". macOS and the CI runner have it |
| Node.js 26 | frontend | The version is in `frontend/.nvmrc`; another major version is refused by `npm` |
| The image `visual-memory-decoder:1` | some ai-service tests; running the ai-service | `infra/scripts/build-decoder.sh`, again once a month (ARCHITECTURE §6.7) |
| `ffmpeg` and `ffprobe` | ai-service tests | The tests make their own small videos. `brew install ffmpeg`, or `apt-get install ffmpeg`. Checked with 9.1 (macOS) and 6.1.1 (Ubuntu 24.04) |
| [uv](https://docs.astral.sh/uv/) | ai-service tests, E2E | installs Python 3.11 and the locked dependencies (`uv.lock`) |

## Commands

Run from the repository root:

```bash
# Backend: unit + integration (Testcontainers)
(cd backend && ./mvnw test)
# plus the opt-in test that needs a real network route (connect timeout to 192.0.2.1)
(cd backend && ./mvnw test -Dtests.network=true)

# ai-service: install the locked environment once
(cd ai-service && uv sync --locked)
# ai-service: lint and formatting (`uv run ruff format .` fixes the formatting)
(cd ai-service && uv run ruff check . && uv run ruff format --check .)
# ai-service: unit + integration (default selection; E2E is excluded)
(cd ai-service && uv run pytest)
# ai-service: unit tests only (no Docker). A -m given here replaces the default -m 'not e2e', so it repeats it.
(cd ai-service && uv run pytest -m "not integration and not e2e")

# Frontend: install the locked packages once, then types, lint, tests and build
(cd frontend && npm ci)
(cd frontend && npm run typecheck && npm run lint && npm test && npm run build)

# End-to-end: build the backend jar, install the browser once, then run the E2E tests.
# The browser tests also need the frontend's packages (npm ci, above).
(cd backend && ./mvnw -q -DskipTests package)
(cd ai-service && uv run playwright install --only-shell chromium)
(cd ai-service && uv run pytest -m e2e)
```

To see the frontend in a browser, run `npm run dev` in `frontend/` and open `http://127.0.0.1:5173`. It forwards `/api` to `http://127.0.0.1:8080`; for a backend on another port, set `BACKEND_URL`, for example `BACKEND_URL=http://127.0.0.1:8091 npm run dev`.

The frontend checks also run on Linux, with nothing written to the checkout:

```bash
REPO="$(git rev-parse --show-toplevel)"
docker run --rm -v "${REPO}/frontend:/repo:ro" node:26-bookworm-slim \
  bash -c 'mkdir /work && cd /repo && tar --exclude=./node_modules --exclude=./dist -cf - . | tar -xf - -C /work && cd /work && npm ci && npm run typecheck && npm run lint && npm test && npm run build'
```

## Video storage in tests

- **Unit tests** of `LocalVideoFileStorage` use JUnit's `@TempDir`.
- **Spring tests** get `app.video-storage.dir=${java.io.tmpdir}/visual-memory-tests/<random uuid>` from `backend/src/test/resources/config/application.properties`. That file is only on the test classpath and overrides the main configuration. `BackendApplicationTests` checks this for its own context. A test class that set the property for its own context would escape that check; none does. Each context leaves an empty directory there; it is safe to delete.
- **Permission tests** (an unwritable root, `.incoming/` or `videos/`, or a directory that cannot be opened to flush it) are skipped when the tests run as `root`, as in the Linux container command below, because root ignores file permissions. They run on macOS and in CI.
- **Not covered by tests:** a `FileChannel` that writes only part of a buffer. `FileChannel` cannot be replaced in a test, so the loop in `writeFully` is checked by reading the code only. The same holds for forcing the content and the directory to disk (`channel.force(true)`) and for creating the temporary file with `CREATE_NEW`: its name is a random UUID, so a test cannot put a file there first. A hard-link failure across two filesystems cannot be tested either; the startup probe is there for that case.
- **Power cut, checked by hand (2026-12-30):** what is not flushed is lost only when the system stops, so killing the process shows nothing. The storage class wrote to a mounted disk image, which was then copied without unmounting it; what only the kernel's memory held is missing in the copy. On ext4 in a privileged container (`losetup`) and on APFS (`hdiutil`), with existing and with new directories: without flushing the directory the video was missing every time, with it present every time. Repeat it when the order of the steps in `store` changes.
- **Start-up probe:** the storage refuses to start when its root, `.incoming/` or `videos/` cannot be written. With a read-only `videos/` the probe file can still be created in `.incoming/` and only the link into `videos/` fails: start-up must fail and leave no probe file behind. That case shows that the probe links from `.incoming/` into `videos/` and not inside one directory.
- **A leftover temporary file is logged without its path:** the test makes `.incoming/` read-only at the moment the content has been read, so the file is stored and only removing its temporary file fails. The store succeeds, and the warning names the leftover file (a random name chosen by the storage) and the exception class. The test expects exactly that form and that the name of the directory appears nowhere in the output, which also rules out a stack trace, whose first line would carry the full path. Skipped as `root`, like the other permission tests. The matching warning for a start-up probe file that cannot be removed has no test, because that failure cannot be caused from outside the class.
- **The lock:** `VideoStorageLockTest` checks it inside one process, where Java itself refuses a second lock. That it stops another process is only shown by the end-to-end tests. One test reads the sources: no other class may name the file `.lock`, because opening it again would release the lock.
- **Time limit:** `LocalVideoFileStorageTest` has a class-level `@Timeout` in a separate thread. A broken size check can loop forever, and without the limit the suite would hang instead of failing (found by the deliberate-defect check).

## Upload service tests

- **`UploadVideoServiceIntegrationTest`** builds the service by hand from the real beans (Testcontainers database) and a `LocalVideoFileStorage` in `@TempDir`, wrapping one collaborator per test to inject a failure: a repository that throws, a storage whose delete fails, a transaction manager whose commit commits and then throws. Its `SpringBean` tests use the real wired bean.
- **Connection measurement:** the test that proves no connection is held during the file write reads the Hikari pool's active connections. The class sets its own `spring.datasource.hikari.pool-name`, which gives it its own Spring context and pool, so no other test class uses that pool; the test asserts the pool name and checks that the count is positive during the inserts (a control that the measurement works). Keep that property unique to the class.
- **Connections given back:** after every test of the class, whichever way the upload ended (success, a rejected file, a failed insert, a failed rollback, a failed commit), the pool must have no connection in use. A defect that skips the rollback leaves one borrowed and fails this check at once.
- **Connection timeout:** the class also sets `spring.datasource.hikari.connection-timeout=2000`. A defect that leaves transactions open exhausts the pool; with the default 30 seconds per test the suite hangs instead of failing (found by the deliberate-defect check). Keep it.
- **Not covered by a real database failure:** a COMMIT that fails inside PostgreSQL (for example a deferred constraint) is simulated with a wrapped transaction manager; the schema has no deferred constraints.
- **`UploadVideoServiceTest`** (mocks) covers the branches that a real database cannot easily produce: a joined transaction, a failing rollback, an `Error`. Every simulated failure carries a made-up marker as its message. Each path that logs (a commit whose outcome is unknown, a failed rollback, a stored file that could not be deleted) must write exactly one event with the exact text, which names the exception class and the video id or the storage key, and the marker must appear nowhere in the output.
- **`UploadVideoServiceWiringTest`** (an `ApplicationContextRunner` with mocked repositories, no database): the configured upload limit reaches the storage, and a video is created at the time of the context's `Clock`.

## Upload API tests

- **`VideoUploadControllerTest`** (`@WebMvcTest`, mocked `UploadVideoService`): the response, the request-shape rules, the stream handling and every failure → status, `code`, fixed `detail` and `instance`. Each failure carries a marker string in its message and in the request; the test asserts it never reaches a response body or the log. MockMvc's multipart builder reads every part's content itself while building the request, so the parts that fail to open or to close are "armed" only after the request is built. A client that accepts only HTML gets `406` and the service is not called. When closing the uploaded part's stream fails, a successful upload is still `201`, with one `WARN` line that names the video id and the exception class only, and a rejected upload keeps its own answer, with the close failure attached to it as suppressed. Every service failure that is answered with a `5xx` must also be logged with its `code`, the route and the exception class.
- **`VideoUploadHttpTest`** (real embedded Tomcat on a random port, Testcontainers database): multipart parsing, limits, malformed bodies (also an invalid chunked encoding over a raw socket), a client that disconnects, and the container error page, which MockMvc cannot show. A client that disconnects gets no response, so the test waits until the server has finished that request (a `ServletRequestListener` bean counts finished requests that carry a test header, so a late notice from another test's request cannot satisfy the wait) before it checks the result and the log. After every rejected request it checks that no rows were added, that `videos/` and `.incoming/` gained no file, and that no multipart temporary file (`upload_*`) is left in `.requests/` of the storage directory (Tomcat deletes them when the request ends, which can be just after the response, so the check polls for up to 5 s).
- **Client fault or server failure.** A failure to receive the upload is not mapped to `400` as a whole. The tests pair each client case with an internal one on both paths:
  - before a handler is chosen (Spring's own parse): a missing boundary, a body without its closing boundary and an invalid chunked encoding are `400`, while an unwritable Tomcat temporary directory (`VideoUploadHttpTest$ServerSideFailure`, permissions removed for the test and restored afterwards) is `500 UPLOAD_FAILED`, logged with class names only;
  - in the controller, after Tomcat recorded a read error: in `VideoUploadControllerTest`, `getParts()` failing with `BadRequestException` is `400 MALFORMED_MULTIPART` and not logged as a server error, with `FileNotFoundException` it is `500 UPLOAD_FAILED`; over real HTTP, a test-only filter records the error the way Tomcat does, and with the temporary directory unwritable the answer is `500` with the upload route as `instance` (the controller's mapping answered). The real client case on this path is the disconnect test.

  The temporary directory tests are skipped when directory permissions are not enforced, that is when the tests run as root (as in the Ubuntu container command below). GitHub Actions runs them, because it runs as a normal user: there, as on macOS, the only skipped test is the opt-in network test (see Commands). To run them on Linux locally, use the container as a normal user; the Docker socket on Docker Desktop is group `root`, hence `--group-add 0` (the `ci-linux-e2e` image is built under *Catalog API tests*):

  ```bash
  REPO="$(git rev-parse --show-toplevel)"
  docker run --rm -u 1000:0 --group-add 0 -e HOME=/tmp/home -v "${REPO}:/repo:ro" -v /var/run/docker.sock:/var/run/docker.sock \
    -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal ci-linux-e2e \
    bash -c 'mkdir -p /tmp/home /tmp/work && cd /repo && tar --exclude=./backend/target --exclude=./ai-service/.venv --exclude=./.git --exclude=./data --exclude=./.env -cf - . | tar -xf - -C /tmp/work && cd /tmp/work/backend && ./mvnw -B test -Dtest="VideoUploadHttpTest*"'
  ```
- **`ProblemErrorControllerTest`** gives the error page every attribute Tomcat records (status, exception, request URI, message, servlet name) plus a query string, each carrying a marker, and checks that the body has only the fixed fields and code, `instance: about:blank`, and that no marker reaches the body or the log. The test request is matched to `/error` as in a real dispatch, so `about:blank` comes from the controller itself and not from a missing route. A recorded status from 400 to 599 is kept (400, 500, 503 and 599 are tested); a direct request and a recorded 200 or 600 are answered as `404`.
- **One limit at a time.** The class runs with a 1 MB upload limit (file ≤ 1 MiB, request ≤ 2 MiB) and `server.tomcat.max-http-form-post-size=64KB`. Each limit test is built so that only one limit can be the cause, and has a control just under it that gets past parsing. The service checks the file size too and answers with the same `413` and code; a container rejection is told apart by `instance: about:blank` (parsing failed before a route matched), the service's by the upload route:

  | Limit | Over (→ `413`) | Control (passes parsing) |
  |-------|----------------|--------------------------|
  | File part (1 MiB) | one file of 1 MiB + 1 in a ~1 MiB request | one file of exactly 1 MiB → `201` |
  | Whole request (2 MiB) | file parts of 1000, 1000 and 50 KiB (each under the file limit; at most 8 KiB over in total) | two 1000 KiB file parts, less than 64 KiB under → `400 DUPLICATE_FIELD` |
  | Form POST (64 KB) | a 100 KiB `title`, far below both other limits | a 60 KiB `title` → `400 INVALID_TITLE` |
  | Part count (50, Tomcat default) | 51 small parts | (the accepted uploads have 2) |
  | Part header (512 bytes, Tomcat default) | a field name of 600 characters | (normal headers) |

  The whole-request limit is refused by its headers since stage A2, so that test sends only those: Java's client can lose the answer of a connection that is closed while it is sending (ARCHITECTURE 10.6).

- **`MultipartFailuresTest`** classifies the cause chains that embedded Tomcat 11 produced in a probe (a throwaway copy of the app, not kept):

  | Request | Cause chain |
  |---------|-------------|
  | No `boundary` parameter | `MultipartException` ← `FileUploadException` |
  | Body without its closing boundary | `MultipartException` ← `IOFileUploadException` ← `MalformedStreamException` |
  | Client disconnects mid-body | `IOFileUploadException` ← `ClientAbortException` ← `EOFException`, thrown by `getParts()` in the controller (see ARCHITECTURE 11.5) |
  | Invalid chunked encoding | `FileUploadException` ← `BadRequestException`, also from `getParts()` |
  | Unwritable temporary directory | `MultipartException` ← `IOFileUploadException` ← `FileNotFoundException` |
  | File, request, part count or part header over a limit | `MaxUploadSizeExceededException` ← the matching Tomcat limit exception |

  The same probe showed that Tomcat drops parts without a name, that a wrong boundary parses as zero parts, and that the `maxFileSize` limit also applies to text fields. The two read failures were found by the independent review: Tomcat records an error on the request, so Spring does not throw the `MultipartException` and the controller's own `getParts()` call fails instead. The first version of the disconnect test checked nothing after closing its socket and passed anyway.
- **E2E** (`test_backend_video_upload_e2e.py`): uploads a small MP4 to the packaged jar and checks the `201` response, the stored bytes in the isolated storage directory and both rows in the isolated database; a rejected upload returns a problem and stores nothing.

## Catalog API tests

The two read endpoints of ARCHITECTURE 11.6.

- **`VideoPageRequestTest`**, **`VideoCatalogParametersTest`**, **`DatabaseFailuresTest`** (plain unit tests): the paging limits and their boundaries (offset exactly 10,000 and one past it, values that would overflow an `int`), the matrix of accepted and rejected query strings and ids, and which exception chains count as "database unavailable".
- **`VideoCatalogServiceTest`** (fakes and a recording transaction manager): the order of the calls, the transaction definition, no job lookup for a missing video, a failing rollback attached to the query's failure and not replacing it, a failing commit reported, refusal to run inside another transaction.
- **`VideoCatalogServiceIntegrationTest`** (Testcontainers, the real repositories). What the fakes cannot show is asked of PostgreSQL itself:
  - *Settings:* a repository wrapper reads `current_setting('transaction_isolation')` and `current_setting('transaction_read_only')` inside the service's transaction; a write there is refused with SQLSTATE `25006`.
  - *Snapshot:* the wrapper inserts a row through a second connection between the service's two queries. The total (or the latest job) must not include it, and the next call must.
  - *Cleanup:* the pool is reduced to one connection, so the next statement provably runs on the connection the service just used. After a success, a missing video and a failing query it must be idle, `read committed`, writable.
  - *Failures:* no free connection; the connection terminated (`pg_terminate_backend`) between the two queries; a row that breaks a domain rule. The first two must classify as unavailable and the pool must recover, the third must not.
  - *Query counts* from Hibernate statistics (prepared statements; the driver's transaction control is not counted): list 2, details 2, missing video 1, also with 100 videos that each have jobs.

  The class starts with a pool of two and shrinks it at runtime, because Flyway needs two connections during start-up and a pool of one cannot start.
- **`VideoCatalogControllerTest`** (`@WebMvcTest`, mocked service): the exact field set of both responses, every rejection → status, `code`, fixed `detail` and `instance`, the failure mapping, `405`/`406`/`404`, and that a marker placed in failure messages and requests reaches neither a body nor the log.
- **`VideoCatalogHttpTest`** (real embedded Tomcat, Testcontainers database): upload → `Location` → details → list, and the `playbackUrl` returns the uploaded bytes; ordering and ties; paging to the end; **a catalog of 10,150 rows** (inserted with `generate_series`), which reports `totalItems` 10,150 while the offset limit refuses the pages past 10,000; malformed and encoded requests over a raw socket, which an HTTP client library would normalize; a spoofed `Host` and `X-Forwarded-*` headers that must not appear in `playbackUrl`; a corrupted row. After every test, each response body received is scanned for the database password (the assertion reports only whether it was found), the storage directory, `storageKey`, `jdbc:`, the database role, `lastError`, exception and package names.
- **Database error logging** (ARCHITECTURE 11.6). `VideoUploadHttpTest$ServerSideFailure` adds a check constraint that refuses one title, uploads it and expects `500 DATABASE_FAILED` with `sqlState=23514` in the log and none of the database's message (`Failing row contains…`, which quotes the title and the storage key), then removes the constraint. `VideoCatalogDatabaseDownHttpTest` expects the outage's SQLSTATE in the handler's line and no Hibernate error line; `VideoCatalogServiceIntegrationTest` checks the same when a connection is terminated mid-request. `ServerErrorLogTest` and `DatabaseFailuresTest` cover the log line and which SQLSTATE values are printed: only a state that is exactly five digits or upper-case letters, so a longer text that merely contains a code is not.
- **`VideoCatalogDatabaseDownHttpTest`** has its own context and stops its own PostgreSQL container: the list and the details must answer `503 DATABASE_UNAVAILABLE` without naming the database, while liveness stays `200` and validation still answers `400`. A one-second pool timeout keeps it short.
- **E2E** (`test_backend_video_catalog_e2e.py`): against the packaged jar, an upload's `Location` leads to its details, the video is listed, and unknown ids, invalid ids and bad paging are distinct problems.

Not tested: the cost of `COUNT` and of the sort on a large table (no performance test exists), and a failure during the commit of a read against a real database.

To run the E2E tests on Linux locally, the container needs Java, uv and Node.js (the image below is local and not used by CI; its `unzip` is for the Maven wrapper, see the requirements at the top); build the jar first (`./mvnw -q -DskipTests package`), since the repository is mounted read-only:

```bash
printf 'FROM ghcr.io/astral-sh/uv:0.13.16 AS uv\nFROM node:26-bookworm-slim AS node\nFROM eclipse-temurin:21-jdk-noble\nRUN apt-get update && apt-get install -y --no-install-recommends unzip libatomic1 && rm -rf /var/lib/apt/lists/*\nCOPY --from=node /usr/local /usr/local\nCOPY --from=uv /uv /usr/local/bin/\nENV UV_PROJECT_ENVIRONMENT=/opt/venv PYTHONDONTWRITEBYTECODE=1\n' | docker build -t ci-linux-e2e -
REPO="$(git rev-parse --show-toplevel)"
docker run --rm -v "${REPO}:${REPO}:ro" -v "${REPO}/frontend/node_modules" -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w "${REPO}/ai-service" ci-linux-e2e \
  bash -c '(cd ../frontend && npm ci) && uv sync --locked -q && uv run --locked playwright install --with-deps --only-shell chromium && uv run --locked pytest -p no:cacheprovider -m e2e --basetemp=/tmp/e2e'
```

This image has no `ffmpeg`, on purpose: the end-to-end job of CI has none either, and pytest loads all test files before it selects the end-to-end ones. So no test file may look for a program while it is loaded.

The repository has the same path inside the container, because the tests mount the bootstrap SQL file from the host by that path. `frontend/node_modules` gets a volume of its own: the packages on a Mac do not run on Linux.

## Content API tests

`GET` and `HEAD /api/v1/videos/{id}/content` (ARCHITECTURE 11.7).

- **`RequestedRangeTest`** (plain unit test): the matrix of `Range` headers. Single ranges and where they are cut; unsatisfiable ranges; several ranges; unknown units; malformed syntax, including non-ASCII digits, signs and spaces inside a range; empty list elements, which are skipped; positions of 19 to 30 digits, compared exactly; the limits on the number of ranges and the header's length, each at the limit and one past it; a repeated header; `If-Range`.
- **`StoredBytesTest`**: the stream that feeds a response yields exactly the promised bytes; a file that grew is not sent past them; a negative skip skips nothing (the stream of a file on disk would move backwards); a file that ends early, is gone or fails to be read (in `read`, `skip` or `available`) is always a `StoredFileReadException`, never a `FileNotFoundException` or an `EOFException`, the two types that the framework swallows or takes for a client disconnect. For a file that ends early, is shorter than the requested start or is gone, Spring's `DisconnectedClientHelper` itself is asked and sees no disconnect. A storage error whose text reads like a network error ("Broken pipe") is a `StoredFileReadException` too, but the helper alone would take it for a disconnect; what the client then gets is checked in `VideoContentHttpTest` (*Failures while sending*).
- **`AbortedResponseFilterTest`**, **`ProblemErrorControllerTest`**: a started response that a handler marked ends with Tomcat's close signal; an unmarked one, or one that has not started, does not; the error page and the last-resort handler write nothing into a started response. When no route matched, the last-resort handler logs `route=(no route)` and never the request path.
- **`GlobalExceptionHandlerTest`**, **`VideoCatalogExceptionHandlerTest`** call their handler directly. A Spring MVC exception that is answered with a `5xx` is a `500 INTERNAL_ERROR` problem, logged once at `ERROR` with the code, `route=(no route)` and the exception's class name, never its message. A failure to write a response that is not a client going away (no real request is known to produce one) is the same `500` problem before the response started; after it started nothing is written, the failure is logged once, and the request is marked so that `AbortedResponseFilter` ends the connection.
- **`VideoCatalogDatabaseDownHttpTest`** also requests the content route with the database stopped: `503 DATABASE_UNAVAILABLE`. On Linux this request reached a pooled connection that had just died, which is how the two faults described in ARCHITECTURE 11.7 were found; **`VideoCatalogServiceIntegrationTest`** now reproduces that on every platform by terminating the connection (`pg_terminate_backend`) just before the lookup, for the content service and for the details.
- **`VideoContentServiceTest`** (fakes): a matching file is located without being read; unknown id; a file that cannot be opened, measured, or has another size; refusal to run inside a transaction.
- **`VideoContentHttpTest`** (real embedded Tomcat, Testcontainers database, real file storage). Requests are written to a **raw socket**, so every header is sent exactly as written (repeated `Range` headers, odd spacing), and bodies are compared byte for byte with the stored file.
  - *Whole file, single ranges, reassembly:* a 300,000-byte random file; consecutive ranges put together have the file's SHA-256.
  - *Spring does not apply `Range` again:* for several ranges, unknown units and `If-Range`, the answer must be `200`, complete, without `Content-Range`. With Spring's own handling it would be `206`, multipart or `416`.
  - *`416` and `400`:* small problem details with the right `code`, `Content-Range: bytes */<size>` on `416` only, and none of the media headers.
  - *`405`:* other methods are answered with `Allow: GET, HEAD`, and no log line carries the request's identifier (Spring's own `PageNotFound` warning would).
  - *`HEAD`:* the storage bean is wrapped by a test `BeanPostProcessor` whose files count how often they are opened and how many bytes are read. `HEAD` must leave both at zero, also for a 256 MB file and with any `Range` header.
  - *`Range` is looked at last:* an unknown id, an invalid id or a query string with any `Range` header, malformed or not, gets its own error.
  - *Stored file problems:* the file deleted, of another size, replaced by a directory or by a symbolic link to a file outside the storage directory, or without read permission (skipped when the tests run as root) → `500 VIDEO_CONTENT_UNAVAILABLE`, and no path or storage key in the response or the log.
  - *Failures while sending:* the wrapper can fail on open, fail after 100,000 bytes, report "file not found", or shorten the real file just before it is opened. Before the response started the answer must be a `500` problem without media headers; after it started, the body must end early with no JSON in it and exactly one `ERROR` line. The wrapper's error can also say "Broken pipe", words that Spring's `DisconnectedClientHelper` takes for a client that went away: the outcome must be the same in both cases, because the handler decides by the exception's type.
  - *Keep-alive:* the other requests are HTTP/1.0, where the server always closes the connection, so they cannot show whether a cut response closes it. One test speaks HTTP/1.1, sends a second request on the same connection after a failed transfer, and expects the connection to end with no second response on it.
  - *Client disconnect:* a client reads 50,000 bytes of a 256 MB file and resets the connection. The request must end (a request listener counts it), the server must have stopped reading the file, and nothing may be logged as an error. This is a separate test from the read failures: the two must not be classified alike.
  - *No database connection during a transfer:* the pool is reduced to one connection while a client stalls in the middle of a 256 MB response; the pool must report no active connection, and a catalog request and another content request must succeed meanwhile.

  The large files are **sparse** (`RandomAccessFile.setLength`): they have a length but occupy no disk space, on macOS (APFS) and on Linux alike.
- **E2E** (`test_backend_video_content_e2e.py`, packaged jar): an upload's `playbackUrl` returns the uploaded bytes, whole (compared by SHA-256), as `HEAD`, and in consecutive ranges; `416`, `400` and the ignored ranges. **Small heap:** a second backend is started with `-Xmx96m`, a 384 MB video is uploaded in pieces and downloaded again in pieces, and the SHA-256 must match. A heap a quarter of the file's size cannot hold it, so this fails if either direction buffers the file.

- **`Accept` is not negotiated** (`VideoContentHttpTest`): with `Accept: application/json`, `video/webm`, `text/html`, `*/*` or a browser's media list, the whole file, a range and `HEAD` are answered as without the header, and `404` and `416` stay `application/problem+json`.

### Browser playback check

Playback and seeking were checked once in a real browser, by automation and not by a person (step 1.10, 2026-12-22). The check is not part of the automated suites and adds no dependency to the project; it used tools already on the developer's machine (ffmpeg to make the videos, a Playwright-driven Chrome).

- **Setup:** the packaged jar on a throwaway Testcontainers database and a temporary storage directory, started with the end-to-end fixtures, with Tomcat's access log switched on by system properties for this run only. Two videos made with ffmpeg (`testsrc2`, 90 seconds, 1280x720, about 34 MB each) were uploaded through the API: a VP8 WebM, and an H.264 MP4 whose index (`moov`) is at the end of the file.
- **In the browser** (Chrome 159 on macOS): the playback URL was opened directly, and the page's `<video>` element was driven by script. For each file it reported the duration (90 s) and the frame size, played from the start, and was moved to 80%, 10% and 50% of the duration; after every move the position was the requested one and playback went on (`currentTime` advanced by 1.5 s, not paused, `readyState` 4, no media error). A frame drawn to a canvas differed at every position, and the browser counted hundreds of decoded frames.
- **On the wire** (the browser's own request list and the server's access log agree): an open-ended `Range: bytes=0-` answered `206` with `Content-Range: bytes 0-<last>/<size>`; a request for the end of the file, which both containers need for their index; and after each move a new `Range: bytes=N-` from the matching position, each answered `206`. The browser abandoned most of these responses part-way, as browsers do; the backend logged no warning or error for them.
- **Not covered:** other browsers (Firefox, Safari) and mobile devices; a person using the player controls; audio; very long or very large files; a slow network.
- The environment, the browser's files and the videos were removed afterwards. To repeat the check, start the jar the same way and open a video's `playbackUrl` in a browser.

Also not tested: slow clients exhausting the request threads; a storage device that fails in the middle of a real read (simulated by the wrapper); a file replaced by another of the same size, which the server cannot detect (ARCHITECTURE 11.7).

## Logs and request identifiers

- **One format everywhere:** the backend logs ECS JSON, one object per line (`logging.structured.format.console=ecs`). A test that starts no Spring context would log through Logback's plain default whenever it ran before the first context, so what it saw would depend on the order of the tests. `dev.visualmemory.support.ApplicationLogging`, a JUnit extension registered for every test class (`META-INF/services` plus `junit-platform.properties`, which admits only this extension), sets logging up from `application.properties` before the first test class. A `logback-test.xml` cannot do it: Spring Boot's JSON encoder needs a Spring `Environment`.
- **Reading the log in tests:** `LogEvents.of(output)` parses the captured output. What must be logged is checked on parsed fields (`messages()`, `countMessages(...)`, `events()` with `level()`, `logger()`, `requestId()`), severity on `log.level` (`atLevel("ERROR")`), and what must never be logged on `text()`: the output as written followed by every string value decoded from it, so that a value JSON escapes (a quote, a tab, a line break, a stack trace in `error.stack_trace`) is still found. `LogEventsTest` checks that decoding on made-up lines (an escaped stack-trace line, a quote and a backslash, a value inside an array) and that a line that is not JSON is kept in `otherLines()`. The E2E tests have the same helpers in Python (`log_events`, `searchable_log` in `tests/e2e/conftest.py`).
- **`RequestIdFilterTest`** (unit): a new UUID for every request (1,000 requests, all different); the identifier in the logging context during the chain and removed after it, also when the chain throws (an unchecked exception, `IOException`, `ServletException`, Tomcat's `CloseNowException`); incoming identifiers ignored (empty, blank, a valid UUID, JSON-breaking characters, 4,000 characters); the error dispatch reusing the identifier; the header set again after a reset.
- **`RequestIdHttpTest`** (real Tomcat, raw sockets): exactly one identifier on every kind of response (200, `HEAD`, 206, 400, 404 from the API and for an unknown route, 405, 406, 415, 416, 500, the actuator, a 201 upload, a 400 that Tomcat sends through the error page), never repeated in the body; a server error logged under its response's identifier; a failure that escapes the application (a test-only filter throws) logged by the error page under the request's identifier; hostile incoming identifiers neither answered nor logged; 40 concurrent failing requests on 4 Tomcat threads, each response's identifier on exactly one logged error; and, through a test-only request listener, no identifier in the logging context of Tomcat's thread before the filters run or after they finish, also when a client disconnects during a transfer.
- **`VideoContentHttpTest`:** a file that cannot be opened (the handler resets the response before answering) and a transfer cut short after it started both answer with an identifier and log the failure under it.
- **End-to-end:** every line the jar writes is a JSON log event (lifecycle scenario), and the ai-service client's warning is logged under the identifier its response carries, with a client's `X-Request-ID` ignored (health scenario).
- **Not tested:** requests that Tomcat rejects before the filter (they get no identifier; observed once with a scratch probe for a malformed request line and an invalid `%zz` escape); Tomcat's own reset when an error page fails (known from reading its code); the logging context on other threads (the backend uses none for requests). Nor is any `DEBUG` output: no backend test runs with `DEBUG` enabled, so the three `DEBUG` lines of the video exception handlers (a rejected upload, a rejected catalog or content request, a client that disconnected) are checked by reading the code. The first two carry only the problem's `code`; the third is a fixed text.

## Health, ai-service client and start-up configuration tests

- **`HealthProbesIntegrationTest`**, **`LivenessWithoutDatabaseIntegrationTest`**: with the ai-service unreachable, liveness has only the application state and readiness only the application state and the database, while the `ai-service` group and the root aggregate are `DOWN`; with PostgreSQL stopped as well, liveness still answers `UP` within 500 ms and readiness reports the database `DOWN`.
- **`AiServiceHealthIntegrationTest`** (real HTTP stub, production client): the `ai-service` group is `UP` when the service is ready, and `DOWN` without details when it is not ready, inconsistent or unreadable, while liveness and readiness stay `200`. The inconsistent answer is a `200` whose status is `UP` and whose database check is `DOWN`: read at face value it is ready, so only the consistency rule makes it `DOWN`.
- **`HttpAiServiceClientTest`** (mocked responses): the status, content-type, body and consistency rules of ARCHITECTURE 11.3, and one `WARN` line per failure that holds neither the body nor the service's address.
- **`HttpAiServiceClientTimeoutTest`**, **`HttpAiServiceClientBodyLimitTest`** (real loopback sockets): the read timeout is a deadline for slow headers, a stalled body and a trickling body (a 300 ms timeout must fire between 250 ms and 1.5 s); a refused connection fails within 1.5 s with a fixed message, no cause and one `WARN` line without the address or the port; redirects are not followed. A body over 64 KiB is refused whether or not its length is declared: from the header alone when it is (no byte of the body is sent), and without waiting for the end of a body that never ends when it is not. The connect timeout needs a network that drops packets, hence the opt-in command above.
- **`HttpAiServiceJobClientTest`** (mocked responses): what every answer about a job means, for both questions: identities, status values, codes of a `404`, content types, and that nothing of an answer reaches an exception or the log.
- **`HttpAiServiceJobClientTransportTest`** (real connections): sizes at the limit, endless and compressed bodies (which are never unpacked), a declared length that is not true, connections that break at every place, the time limit, many callers at once, and connections that stay open. `RawHttpServer` sends the exact bytes, because the JDK's server refuses to break the rules of HTTP.
- **End to end, the client:** `test_backend_job_client_e2e.py` runs `tests/e2e/java/JobClientProbe.java` with the classes of the backend's jar against the real ai-service. It needs a JDK, because Java compiles the program when it starts it.
- **End to end, the thumbnail:** `test_backend_thumbnail_transfer_e2e.py` uploads a video to the backend and takes over its picture with `ThumbnailTransferProbe.java`, which starts the backend's own beans without a web server. The program is also killed (SIGKILL) while the transaction is open and right after its commit: it says when it has reached that place, so the test does not wait a fixed time.

## What a change of the ffmpeg commands must not change (checked by hand)

On 2026-12-30, before and after stage A1, facts, times, thumbnail, all pictures of the evidence and the sound were compared byte by byte, with ffmpeg 9.1 (macOS), 7.1.6 (Debian 13) and 6.1.1 (Ubuntu 24.04). Repeat it when the commands change. The videos are not in the repository.

| Videos | Source and permission | Result on all three |
|---|---|---|
| 18 from phones and cameras, among them Nokia 6.1, an iPhone Live Photo, FLIR, and Sony A7 III in 4K with PCM | [metadata-extractor-images](https://github.com/drewnoakes/metadata-extractor-images): "You are free to use these media files however you wish" | 16 the same, 2 refused (MPEG-4 Part 2) |
| 21 for browsers: 4K and HDR in HEVC, AV1, silent, rotated, several pictures and sounds | [Chromium's media test data](https://chromium.googlesource.com/chromium/src/+/refs/heads/main/media/test/data/), BSD licence | 19 the same, 2 refused (Theora and SubRip; ADPCM) |
| 3 screen recordings | Wikimedia Commons: [1](https://commons.wikimedia.org/wiki/File:InFocus_M330_screencast_Mobizen_20150727.webm) (Apache 2.0), [2](https://commons.wikimedia.org/wiki/File:Screencast_of_Cfait_v0.4.1_(GUI).webm) (CC0), [3](https://commons.wikimedia.org/wiki/File:VisualEditor_screencast_-_2013-06-06_-_editing_categories_and_viewing_languages.webm) (CC BY-SA 4.0) | the same |
| 12 s in 4K | NASA, `GSFC_20190626_WFIRST_m13235_widefield_Animation` | the same |
| 23 made by ffmpeg: covers, subtitles, rotated, beginning late, uneven times, cut off | – | the same |
| 10 large pictures, 5948 x 5948 and 8704 x 4352 in each of the five formats | – | the same: the first accepted, the second "too large" |
| 300 damaged on purpose | – | same facts and same reasons on macOS and Ubuntu. The bytes of some thumbnails differ, as they do between two runs of the same code |

**Debian's ffmpeg 7.1.6** is the one of the decoder's container since stage B. It states a shorter length for videos that it *makes*, so the tests make their videos with the ffmpeg of the computer, and only read them in the container.

## Thumbnail tests (backend)

- **`VideoThumbnailServiceTest`** (without a database): what is asked, in which order, and when nothing is asked at all.
- **`VideoThumbnailServiceIntegrationTest`** (real PostgreSQL): several transactions at once. The other thread acts at a fixed place, just before or after the picture is saved, and that it waits for a lock is read from `pg_stat_activity`. It is read through a connection of its own, because inside a transaction PostgreSQL keeps showing the first answer. One test shows on purpose what happens if the creator of a job does *not* lock the video.
- **No picture is read for a list:** PostgreSQL counts the blocks that it reads of the pictures (`pg_statio_user_tables`). The test also reads a picture, to show that the count would notice it.
- **`IngestionJobOrderMigrationTest`** runs the real migrations up to version 3 in a schema of its own, adds jobs in another order than their times, and then runs `V4`.
- **Tables with thumbnails:** a job that a picture came from cannot be deleted, so a test that stores a picture has to delete it afterwards. Otherwise every later test that empties the tables fails.
- **`AiServiceClientConfigurationTest`**, **`AiServicePropertiesTest`**, **`AiServiceHealthIndicatorTest`**, **`TransportFailureTypeTest`** (unit): the client wiring, with the configured connect timeout on the `HttpClient` bean; the base-URL rules, whose messages never echo the value (also for a URL without a host and one with credentials); both timeout ranges at their limits, and a context given a value outside its range does not start; the fixed reason codes; the failure type named in messages.
- **`DatabaseCredentialsValidatorTest`** (unit): a data source without a password, or with a blank one, is refused with a message that names `BACKEND_DB_PASSWORD`. Not covered: that the validator is active in the application. The test creates the validator itself, and no test starts the application without a database password, so its `@Component` annotation is checked by reading the code.

## End-to-end tests

`ai-service/tests/e2e/` checks the backend jar, the ai-service, an isolated database and the frontend together. It lives in the ai-service test tree because it reuses that tree's Testcontainers setup, the database bootstrap and the stalling TCP proxy, along with the pinned Python dependencies. The browser tests also need Node.js, the frontend's packages and Playwright's Chromium (see the commands at the top).

What a run does:

1. Starts an isolated PostgreSQL container and runs the role/schema bootstrap.
2. Starts the backend jar (`java -jar`, from `JAVA_HOME` or `PATH`) on a free loopback port, with the container's `backend_app` credentials.
3. Starts the ai-service from the checkout (`python -m uvicorn app.main:create_app --factory`, with the project's interpreter) on a free loopback port.
4. Checks these scenarios:
   - **healthy stack:** the backend's `ai-service`, readiness and root health groups are `UP`;
   - **database hangs mid-query:** a TCP proxy stops forwarding after the first query. Python readiness returns `503` and the backend's `ai-service` group returns `DOWN`, both within the 3 s budget (+0.5 s margin). Backend liveness is unaffected, the stalled connections are released, and the backend logs no transport failure;
   - **ai-service stopped:** the `ai-service` group is `DOWN`, while liveness and readiness stay `UP`; the client logs one warning, under the `X-Request-ID` the server gave that request, and the `X-Request-ID` the test sent is neither answered nor logged;
   - **video upload:** `POST /api/v1/videos` stores the file and both rows; a rejected upload stores nothing;
   - **catalog and playback:** the upload's `Location` leads to its details, and its `playbackUrl` returns the same bytes, whole and in ranges; a second backend with a 96 MB heap uploads and plays back a 384 MB video (see "Content API tests");
   - **the whole life of two videos** (`test_backend_video_lifecycle_e2e.py`): one continuous scenario on a database and a storage directory of its own (see below);
   - **the frontend in a browser** (`test_frontend_browser_e2e.py`): two user scenarios, see below, and an upload sent by a page of another site, which the backend must refuse.
5. Searches every service's log for the run's random passwords when the process stops, in the text as written and in every value decoded from the backend's JSON lines, and only then redacts it.

Details:

- **Child process environment:** the child processes get only `PATH`, `HOME`, `JAVA_HOME`, `TMPDIR`, `LANG` and `SYSTEMROOT` from the parent environment, plus their test configuration.
- **Isolation of the backend (storage and database):** the backend gets `VIDEO_STORAGE_DIR` set to a fresh pytest temporary directory, and the address and random password of the isolated database. It is started in the temporary directory of its log, because the default `../data/storage` is relative: from a folder of the checkout it would be the development storage. The harness (`backend_jar` in `tests/e2e/conftest.py`) checks this itself:
  - before it starts anything, it refuses a storage or working directory inside the repository;
  - after the start, it hands the backend to a test only if the backend's start-up line names exactly the given directory and the isolated database holds sessions of this launch. They are recognized by a JDBC `ApplicationName` that is unique to the launch. Otherwise the test fails before it sends a request.

  What the backend writes while it starts (the migrations, the storage probe) comes before the second check. The working directory keeps that part of the storage out of the checkout, and the random password, which no other database knows, keeps the migrations in the isolated one. `test_isolation_checks.py` (unit, no Docker) shows each check failing. `test_backend_video_storage_e2e.py` checks that the backend prepared and logged the directory, and that sessions are counted by the launch's name only. That the working directory is the one passed to the check is seen by reading `backend_jar`.
- **Logs:** written to pytest's temporary directory (`--basetemp` to choose it).
- **Lifecycle scenario:** the other modules share one database, so none of them can rely on an empty catalog. `test_backend_video_lifecycle_e2e.py` starts a second container and its own backend. In order, it checks that:
  1. the jar itself applied every migration found in `backend/src/main/resources/db/migration` to the empty database, and the catalog is empty (a jar older than the migration files fails here);
  2. an MP4 and a WebM with different contents are uploaded;
  3. every column of both `videos` rows and of both `PENDING` jobs is as expected (no attempts, due at once, written at the same instant as the video), and the stored files hold the uploaded bytes;
  4. the catalog lists the newer video first, and paging one item at a time gives each video its own page;
  5. each video's details lead to a `playbackUrl` that returns that video's own bytes, whole, as `HEAD` and in ranges;
  6. refused requests (four kinds of rejected upload, unknown and invalid ids, bad paging, an unsatisfiable and a malformed range) leave the rows, the stored files and `.incoming/` exactly as they were;
  7. at the end the backend's database sessions exist and are all idle (its connection pool, with no transaction left open), and its log has none of the run's passwords, consists only of JSON log events, and has no event at level `ERROR`. The password check comes first, so a failure of the next ones cannot print a password; and the test first finds an `INFO` event, which shows that levels are read the way the last check expects.

- **Who reaches the backend:** `test_backend_network_e2e.py` starts the jar without an address and asks it through `127.0.0.1`, `localhost` and the address that other computers would use, which must refuse. A second test opens it on purpose: it shows that the first one would notice an open backend. For a few seconds, that throwaway backend can really be reached from the network. The third gives an empty address, which must stop the start. Without a network the first two are skipped. All other end-to-end tests use the default address too.
- **Foreign host names:** `test_allowed_hosts_e2e.py` sends requests byte by byte, because no HTTP library would send a wrong `Host`: ten forms to the backend and the ai-service, and a foreign name to both ways of running Vite. It also checks that a refused request reads, deletes and stores nothing, with the same request under our own name as a control. That the very first request after a lazy start is checked is tested in `AllowedHostLazyStartTest`, because the end-to-end harness refuses a backend that has not reported its storage directory yet. A real hostile page in a browser was tried by hand only (PROCESS.md): Playwright answers some of the browser's questions itself, which makes such a test easy to get wrong.
- **Leftovers of a crash:** `test_backend_leftovers_e2e.py` kills the jar (`SIGKILL`) while a request arrives and while the file is copied, starts it again on the same storage directory, and finds no temporary file and every stored video. Further: a second name of a stored video is gone after a start; a second backend on another port is refused, says why, and changes nothing; the lock is free after `SIGKILL`. The power cut itself is only simulated by adding the second name.
- **Files without a video:** `test_backend_interrupted_files_e2e.py` has a database of its own, because it slows down and blocks the tables of the videos. A trigger stops inside `COMMIT` at a lock that the test holds (`CommitGate`). So the backend is killed exactly there, and the test decides whether PostgreSQL finishes the commit before, during or after the next start. No waiting time is involved. After each scenario `assert_complete` compares three lists: the videos in the database, the files on the disk and the notes. It takes about three minutes, mostly for starting the backend about 35 times. `Installation.launched` hands over a backend that is still starting, so that also the recovery can be killed.
- **Upload protection:** `test_backend_upload_protection_e2e.py` uses the default limits of the jar: 1,200 stalled connections beside the list of videos and the health checks, places that are free again when the clients are gone, and a reserve that is larger than the disk. In the browser, `test_a_refused_upload_is_explained` refuses 100 MB while Chromium is still sending. The cases in detail are in the backend's `UploadProtectionHttpTest`, with two places, a small imaginary disk and a pause of three seconds. After each of its tests all places must be free, and no file and no note may be left.
- **One database, one storage directory:** the backend refuses a second directory as long as there are videos (ARCHITECTURE §10.5). Most modules share a database, each with a directory of its own, so `backend_jar` empties the backend's tables before it uses a new directory (`forget_other_storage`). Two backends at the same time need two databases.
- **Browser scenarios:** the frontend is built from the checkout into a temporary directory and served by `vite preview` in front of the jar. Only the whole chain is checked here, because the frontend's own tests replace the server and so cannot notice, for example, a wrong address. The details of each screen stay in those tests.
  1. A folder is created, a video is uploaded into it through the dialog, its length appears, and it plays to its end. The video is `files/lecture.webm`, four seconds of a test picture (20 KB): Playwright's Chromium cannot play MP4.
  2. A video is renamed, moved to a folder, found by its title and deleted; its file is gone from the storage.
  - Not covered: other browsers, small screens and dragging. The last two were checked with scripts that are not kept (PROCESS.md).
- **Comparing contents:** whole files and large ranges are compared by length and SHA-256 (`digest` in `tests/e2e/conftest.py`), never as raw bytes. With `CI` set, pytest explains a failed comparison with a full diff of both operands, and its cost grows with the square of the size: 13 seconds for 20 KB against 10 KB, 53 seconds at twice that. A real failure of a 1 MB comparison would end as a job timeout without a message. Byte slices of up to 1,000 bytes are still compared directly; their diff takes milliseconds. Each digest comparison was checked once with faults added on the test side (one byte flipped, the last byte dropped, the bytes replaced): with `CI` set, each fault failed the test at that comparison within two seconds.
- **Shared HTTP helpers:** the upload, catalog, content and lifecycle modules build multipart bodies and send requests with the functions in `tests/e2e/video_api.py`; fixtures and the process harness are in `tests/e2e/conftest.py`.
- **Backend jar:** found as the single `backend/target/backend-*.jar`. Set `E2E_BACKEND_JAR` to use another one; a missing jar fails the run with a clear message.
- **Ports:** only loopback ports chosen at runtime, so the run does not clash with services already running on 8080/8000.

## Running the Python suite on Linux locally

CI runs on Linux, and some socket behavior differs from macOS. To reproduce CI before pushing, run the suite in an Ubuntu 24.04 container. Mount the repository read-only at the same path (Testcontainers bind-mounts `infra/postgres` by host path), and keep the virtualenv inside the container:

```bash
# image: ubuntu:24.04 + the uv binary of the version pinned in CI + the Docker client of GitHub's computers
cat > /tmp/Dockerfile.ci-linux <<'DOCKERFILE'
FROM ghcr.io/astral-sh/uv:0.13.16 AS uv
FROM docker:28.0.4-cli AS docker
FROM ubuntu:24.04
COPY --from=uv /uv /usr/local/bin/
COPY --from=docker /usr/local/bin/docker /usr/local/bin/
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends ca-certificates ffmpeg && rm -rf /var/lib/apt/lists/*
ENV UV_PROJECT_ENVIRONMENT=/opt/venv PYTHONDONTWRITEBYTECODE=1
DOCKERFILE
docker build -t ci-linux -f /tmp/Dockerfile.ci-linux /tmp

REPO="$(git rev-parse --show-toplevel)"
docker run --rm -v "${REPO}:${REPO}:ro" -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w "${REPO}/ai-service" ci-linux \
  bash -c 'uv sync --locked -q && uv run --locked pytest -p no:cacheprovider -m "not e2e" \
    --ignore=tests/decoding/test_container_sandbox.py --ignore=tests/integration/test_real_decoder.py'

# The two left out give their videos to further containers, so Docker has to find them under the same path.
SHARED=/tmp/ci-linux-tests && mkdir -p "${SHARED}"
docker run --rm -v "${REPO}:${REPO}:ro" -v "${SHARED}:${SHARED}" -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w "${REPO}/ai-service" ci-linux \
  bash -c "uv sync --locked -q && uv run --locked pytest -p no:cacheprovider --basetemp=${SHARED}/t \
    tests/decoding tests/integration/test_real_decoder.py"
```

The version of Docker's client matters: without its server, `docker info` of 28.0.4 ends with exit code 0, and that of 28.5.2 and later with 1. GitHub's version is in the [list of its image](https://github.com/actions/runner-images/blob/main/images/ubuntu/Ubuntu2404-Readme.md) (28.0.4 on 2027-01-02). Docker's server is still the one of this computer, so a difference there shows only on GitHub.

`TESTCONTAINERS_HOST_OVERRIDE` is needed only on Docker Desktop, where sibling containers are reached through `host.docker.internal`. Write `${REPO}` in braces: in zsh, `$REPO:ro` would be read as a `:r` modifier.

The backend suite runs the same way in `ci-linux-e2e`, the image built under *Catalog API tests* from the official Temurin image (Ubuntu 24.04). The repository is mounted read-only and copied inside the container without its `.env`, so Maven's `target/` stays in the container and the tests' working tree holds no development configuration:

```bash
REPO="$(git rev-parse --show-toplevel)"
docker run --rm -v "${REPO}:/repo:ro" -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal ci-linux-e2e \
  bash -c 'mkdir /work && cd /repo && tar --exclude=./backend/target --exclude=./ai-service/.venv --exclude=./.git --exclude=./data --exclude=./.env -cf - . | tar -xf - -C /work && cd /work/backend && ./mvnw -B verify'
```

Read the result from Maven's final `Tests run:` line. Surefire's per-class `.txt` summaries show `0` for a class whose tests are all in `@Nested` classes; the XML reports list every test case.

**Socket rule for test helpers:** on Linux, `close()` does not wake a thread blocked in `recv()` on the same socket. While that call is in progress, it does not even send a FIN. On macOS it does both. Code that must release a blocked reader calls `shutdown(SHUT_RDWR)` first:
- `ConnectionDeadline` does this in production code.
- The stalling proxy does it in the tests.

Writing to a socket whose peer was shut down raises `BrokenPipeError` on Linux, while macOS accepts it silently. If a test hangs, pytest dumps every thread's stack after `faulthandler_timeout` (120 s, `pyproject.toml`).

## Reading videos (ai-service)

**No test may write to the repository's `data` directory.** `tests/conftest.py` makes a test fail at once that uses it for evidence, and compares the whole directory before and after every run, which also covers services that run as their own process. Do not run the ai-service's development instance during a test run: its files would be reported as a change.

Every video is made by ffmpeg during the test, in a temporary directory that is also the test's storage (`tests/indexing/media.py`). No file is committed, and the development storage is never used.

- **`test_external_program.py`**: small Python scripts that each misbehave in one way: no output, an incomplete line, endless output, a closed output, an ignored request to end, a child process, 35 MB of error texts. The time limit holds, both processes are gone, no file stays open, and 200 MB of output does not stay in memory.
- **Which ffmpeg the tests use** (`tests/decoders.py`): the application decodes only in containers. Most tests are about what is done with the result, and start ffmpeg thousands of times. They use the ffmpeg of the computer, through the same script `run-decoder`, without any isolation. This decoder exists only in the tests. The same tests run in containers with `TEST_DECODER=container uv run pytest tests/indexing tests/integration/test_visual_evidence.py`; CI does that in a job of its own.
- **`tests/decoding/test_container_sandbox.py`** (needs Docker and the image): what an attacker inside the container would try, each limit used up, each restriction left out once, and a service that is killed at different moments. Containers of others are there during these tests and have to survive them.
- **`tests/decoding/test_received_files.py`**: the archives of a decoder that was taken over. **`tests/integration/test_real_decoder.py`**: the whole service with containers only; the programs of the computer cannot be found there.
- **`test_packet_timeline.py`**: the duration from packet times, without ffprobe: offsets, order, missing, negative and non-finite values, the 12 hours exactly and one millisecond more, the longest line and one byte more, and memory that does not grow.
- **`test_video_probe.py`**: the real ffprobe with real files: ordinary, silent, rotated, with subtitles, sound only, a song with a cover picture, cut off, damaged, another format under a video's name, playlists that point to another file, and WebM without a stated duration. One test records a limit: damage in the middle is not noticed.
- **`test_media_commands.py`** and **`test_ffprobe_refusals.py`**: the restrictions themselves, that no other module starts ffprobe or ffmpeg for a video, and which error texts count as a refusal. Lines that only look similar, or that come from the video, do not.
- **Rare formats in the tests:** `make_webm_with` writes any stream into a file that calls itself a WebM, as an attacker would. The files are valid. No test contains an attack on a decoder.
- **`test_video_probe_answers.py`**: a shell script in place of ffprobe, for answers that no real file gives reliably, such as sizes at the limit, disk errors and a killed program. A directory in place of the video stands for a disk that cannot be read. That the real ffprobe gives these answers when a disk fails was checked once by hand, on Linux, with a library that makes `read()` fail (2026-12-27).
- **`test_segmentation.py`**: the boundaries around one, two, three and a hundred segments, 500 random durations and settings (a fixed seed), and 12 hours with the most demanding settings: no gap, no other overlap than the one asked for, and nothing outside the video.
- **`test_frame_extractor.py`**: the real ffmpeg with videos in which every picture tells its own number, so a wrong time is noticed: late starts, a negative start, picture or sound first, uneven times, and parts against the whole. Also what counts as a difference, sizes and damaged videos.
- **`test_frame_selection.py`**: the rule for what is kept, with lists of times.
- **`tests/integration/test_visual_evidence.py`**: database, files and ffmpeg together. The process "crashes" before, in the middle of and after the publication of files, and around a commit whose outcome is unknown; then the evidence must be complete, with one file for each row and nothing else, and files of saved rows untouched. Also limits while ffmpeg writes, other settings, a missing file, a failing disk, and moving, still, written and flashing videos. Five missing seconds are accepted and six are not, before, after and across the border of two parts, also if the video begins in the middle of a second.
- **`test_audio_extractor.py`**: the real ffmpeg with videos in which a short tone begins at every whole second, so sound that moved is noticed: late starts, gaps, sound shorter or longer than the picture, silence, damaged packets, and a change from mono to stereo. Also shutdown, time limit, full disk, and no file left behind.
- **`test_missing_seconds.py`**: how much of a video may be unreadable.
- **`tests/ml/test_answer_checks.py`**: every kind of wrong answer of a model.
- **`test_analysis_step.py`**: the order of the analysis with made-up stages and results in memory, without a database: failures, shutdown, a changed video or model, what belongs to the identity of a run, and twelve hours of made-up evidence, during which the results that exist anywhere in memory are counted.
- **`tests/integration/test_analysis_results.py`**: the rules for saving results, each for PostgreSQL and for the test double in memory (`tests/fakes/results.py`), so that the fast tests do not rest on a double that behaves differently.
- **`tests/integration/test_analysis.py`**: worker, database, ffmpeg and the simulated models of `tests/fakes/`. Failures and a save with an unknown outcome; then everything must be there exactly once, and only the missing batches may have been repeated. A second job in which each model is changed in turn may repeat only its own analysis. Files that are replaced between and during attempts.
- **`tests/integration/test_crashes.py`**: real crashes. `crashing_worker.py` is a worker in a process of its own that kills itself with SIGKILL at a given place. Also an ffmpeg that outlives its worker, and a crash of PostgreSQL. Also around the search index: before, while and after it is built, while it is published, and right after the end of the job. *Not covered:* a loss of power, which depends on the disk and the system.
- **`test_segment_content.py`** and **`test_search_index.py`**: the rules of the search index without a database: the borders of the segments to the millisecond, slides that stay, missing seconds, that every kept picture is in the segment of its own time, and which index may replace another one.
- **`tests/integration/test_private_text_in_database_log.py`**: the real tables refuse rows with made-up words, and the log of the real server is searched for them. A last, recognizable error shows that the log has arrived, and one test without the setting shows that the words would be found. The backend's `VideoUploadHttpTest` does the same for a title.
- **`tests/integration/test_search_indexes.py`**: building and publishing with a real database. Two jobs publish at the same time in both orders, with and without an active index, and eight at once; one test stops the older job between its comparison and its change. The made-up results say that they are real, because a simulated index is never published; they exist only in the throwaway database.
- **`test_text_preparation.py`** and **`test_text_vector_stage.py`**: 3,000 random difficult texts are divided without losing a character; limits of batches and pieces; opposite pieces; wrong answers of a model; what belongs to the identity.
- Vectors of text in the integration tests: reuse and its limits, every way in which an index may or may not replace another one, a memory that is always full, a worker and a PostgreSQL that are killed while text is encoded, and that neither words nor vectors reach the log of the service.
- **`tests/integration/test_retrieval_tables.py`**: every forbidden combination is sent to PostgreSQL itself, for example a run of another video in an index.
- **`tests/test_simulated_models_stay_in_tests.py`**: the service imports nothing from the tests, has no model, and never allows simulated ones.
- *Not automated:* which picture Chrome shows at which time was checked once with an installed Chrome (2026-12-27, ARCHITECTURE §6.3), because the Chromium of the tests cannot play MP4.
- **`test_picture_quality.py`**: the measures against pictures drawn in Python with known faults (`pictures.py`): bright and dark slides, blur in several strengths, noise, a fade, plain colours, and one picture calculated by hand.
- **`test_thumbnail_maker.py`**: the real ffmpeg. Five different slides are shown around the five positions and only one is sharp; the JPEG must be that one, for each of the five. Also false claims about the shape of the points, dark beginnings, videos that show nothing, short, upright, rotated, very tall and partly damaged videos, and stand-ins for an ffmpeg that fails, hangs or prints without end.
- **`tests/integration/test_video_processing.py`**: the whole service with a database: bad videos fail with a reason and the next one succeeds, a shutdown in the middle of ffprobe, and no path or file name in logs and answers.

## Script tests

`ai-service/tests/scripts/` runs the repository's two shell scripts as child processes on made-up files. The tests need `bash` and `grep`, and no Docker.

- **`test_db_bootstrap.py`**: a copy of `infra/scripts/db-bootstrap.sh` runs in a made-up tree with its own `.env`, and a stand-in for the `docker` command records what it is given. The repository's `.env` is never read. Checked: the file is read as text, so a line that is a command, or a command inside a value, is never run; the database name and user reach `psql` as arguments, and the two passwords only through the environment; a value that is not plain (quotes, a space, a comment after it, `$`, a backslash, backquotes, a Windows line ending) is refused with a message that names the setting and shows no part of the value; a setting missing from the file is not taken from the caller's environment. Not covered: the real `docker compose exec` call, which needs the development container. The SQL itself runs against a throwaway container in the integration tests.
- **`test_credential_scan.py`**: `.github/scripts/check-no-credentials.sh` must report one made-up line for each of its patterns by file name and count, never by its text. It must leave masked values, placeholders and a URL with a masked password alone, name only the files that match when it searches a folder, and end with an error, not a clean result, for a file it cannot read (that test is skipped as root). The suite runs the script with BSD grep on macOS and with GNU grep on Linux.

## Keeping credentials out of reports and logs

Test passwords are random per run, so no pattern scan can recognize them. The tests keep them out of the reports that are kept or uploaded:

- Leak checks use `leaked_secrets(text, secrets) == []` (in `tests/conftest.py`) instead of `secret not in text`. A failing assertion then shows only positions, never the secret. Other checks of the same text come after it, because a failed check of a text prints that text.
- When an E2E service process stops, the harness (`running` in `tests/e2e/conftest.py`) searches its log for the run's secrets as the process wrote it, redacts it (`[REDACTED]`), and then fails the test if a secret was found. That failure is shown without a traceback, because a traceback would print the arguments of the harness function, which are the secrets. `test_log_redaction.py` shows it failing on made-up secrets. The tests' own checks read the log of a backend that is still running, so they also see it as written. A check of its contents comes after the search for the run's secrets, or shows only True or False when it fails, because a failed check of a text prints the text it searched.
- pytest JUnit reports are written with `junit_logging=no`, so captured logs are not included. The console still shows the captured log of a failed test, so a password that the code under test logged appears there.
- pytest runs with `--tb=short` (`pyproject.toml`). A full traceback prints the arguments of every function on the way, and for a failed database connection those include the connection string with its password. This is a precaution, not a guarantee: `--tb=long` or `--showlocals` on the command line print them again.
- A test database container that cannot be started is reported in fixed words (`start` in `tests/integration/conftest.py`), and an error of the clean-up that follows does not carry the library's error along. The library's own error quotes its readiness command, which carries the container's administrator password.
- These checks and the redaction look for a secret's complete value. Output that held only a part of a password would pass the checks, and the redaction would leave that part in the log.
- The configuration tests are the exception. `tests/core/test_rejected_configuration.py` rejects made-up ai-service configurations, in the process and by running the two commands that build the settings (the service start and `alembic current`) as child processes whose database address is one where nothing listens. `leaked_pieces` (`tests/conftest.py`) then looks in everything they print for any four characters of a made-up secret, so a value printed only in part is found too.

In CI, `.github/scripts/check-no-credentials.sh` is the second line of defence. It scans reports and logs for structured credentials (key=value secrets, credentials in URLs, private keys, tokens) before upload. You can run it locally on any path, e.g. `.github/scripts/check-no-credentials.sh backend/target/surefire-reports`.

## Continuous integration

The workflow runs the same suites as the commands above, with these differences: the backend job runs `./mvnw verify` once (the tests and the jar in one run), the end-to-end job uses that jar instead of building its own, and the Python commands add `--locked` and the JUnit report options. See the CI section of the [README](../README.md). Verified locally:
- the job commands were run in sequence;
- the workflow was checked with actionlint;
- the scan script was tested with both BSD and GNU grep.

The first run on a GitHub runner exposed the two macOS/Linux differences described above. Both are fixed and were verified in the Ubuntu 24.04 container.

## Updates of dependencies

`.github/dependabot.yml` lets GitHub propose updates as pull requests, once a month. Each one runs the whole CI. Nothing is merged automatically.

| Area | Alerts about known vulnerabilities | Regular updates |
|---|---|---|
| `backend/pom.xml` | yes; for libraries of libraries only with "Automatic dependency submission" | yes |
| `ai-service/uv.lock` | expected; to be checked after switching the alerts on | yes |
| `frontend/package-lock.json` | yes | yes |
| Actions of the workflow | **no:** GitHub gives none for actions pinned to a commit | yes, hash and comment together |
| PostgreSQL image | **no** | a reminder only, see below |
| Maven itself (`backend/.mvn/wrapper`) | no | yes, together with the backend |
| The base image of the decoder | **no** | yes; afterwards the image has to be built again |
| Java, Node.js and uv themselves, the packages in the decoder's image and those of Ubuntu | no | no: by hand (`infra/scripts/build-decoder.sh` once a month) |

- **Regular updates wait** until a version has been public for 7 days, or 30 days for a major version. For the actions and the image it is always 7, because Dependabot cannot tell major versions apart there. **Security updates do not wait:** GitHub applies neither the cooldown nor the monthly schedule to them ([reference](https://docs.github.com/en/code-security/reference/supply-chain-security/dependabot-options-reference#cooldown-)).
- **Switched on in the settings of the repository, not in the file:** Dependabot alerts, Dependabot security updates, automatic dependency submission.
- **Before merging:** the CI is green, the release notes are read, and only the expected files have changed. Afterwards `git pull`.
- **The PostgreSQL image** is named in three places, and Dependabot changes only `infra/docker-compose.yml`. `ai-service/tests/test_postgres_image.py` then fails on purpose. Close the pull request, change all three places in one commit, and run all suites. The development database gets the new image only with a backup and an approval of its own.
- **PostgreSQL stays at version 17.** The version in a tag such as `0.8.2-pg17` is the one of pgvector. Dependabot compares only tags with the same ending: started with `0.7.0-pg16` on a copy, it proposed `0.8.7-pg16`, although images for 17, 18 and 19 existed. The same test refuses every ending but `-pg17`, so this does not depend on Dependabot.
- **Checking a change of the file:** `check-jsonschema` with the schema of [SchemaStore](https://github.com/SchemaStore/schemastore/blob/master/src/schemas/json/dependabot-2.0.json). What GitHub makes of it is shown under Insights, Dependency graph, Dependabot.

## Future: evaluation of AI capabilities (not implemented)

**Nothing in this section exists yet.** No test, dataset, script or measured result covers search quality, speech recognition, OCR, answers, summaries or assessment. Every suite described above tests the backend and the ai-service skeleton only.

AI evaluation starts with Phase 4 (ARCHITECTURE.md, Section 15). The planned metrics are in ARCHITECTURE.md, Section 9.2, and the candidate metrics for later capabilities are in Section 17.8. No number is written down before it is measured (Section 9.1).

When evaluation is added, this section is replaced by the commands that run it.

### Planned additions (2026-12-28)

**The direction is approved, and nothing is built.** They belong to P1 to P15 of [ARCHITECTURE.md, Section 17.11](ARCHITECTURE.md#1711-planned-directions-questions-evidence-and-load), which names the target phases and acceptance criteria. The metrics are in its Section 17.8.

Two kinds of checks are kept apart:

- **Tests** have one right result, run in CI with simulated models, and must always pass: limits, permissions, cancellation, merging of times.
- **Evaluation** measures quality with real models on labelled videos. It runs separately, and its result is a report and not "passed".

**Evaluation: which questions are needed**

| Group | Example | What it shows |
|---|---|---|
| No answer in the video | A topic near the video's, but never mentioned | False answers |
| Negative | "Does he mention red-black trees?" when he does not | That the reply is "not found in what was analysed" and not "no" |
| Answerable, but hard | Said once, or shown for two seconds | False refusals, reported next to the false answers |
| Misspelled | "AVL rotaton" | The loss against the correctly written question |
| Paraphrased | Other words than the speaker's | Semantic search without the lexical one |
| Ambiguous | "The tree", in a video with two | Whether asking back happens when needed, and not for clear questions |
| Several tasks | "When is X, and how does it differ from Y?", also with one part that has no answer | Each part on its own |
| Follow-up | "And after that?" | Comparison with the same question written in full |
| Time | "First", "after the example", "how often" | Order and counts, against labelled times |
| Repeated event | The same slide three times | Every occurrence found, and none shown twice |

- A question "without an answer" is labelled by a person who checked the whole video. Otherwise a right answer could be counted as wrong.
- Videos are divided into development and test by video and by source: parts of one course or series stay together. The test videos are not used to choose a threshold.
- When a new method finds moments that nobody labelled, they are looked at before they count as wrong.
- Lectures are only one group. Films, sport, interviews, screen recordings and videos without speech are measured too.
- Results come with their uncertainty between videos, and worse results are reported like better ones.
- False positives and false negatives are reported together, and separately for speech, on-screen text and picture, and for each kind of video.
- Where a failure began is noted: the evidence was missing, was not found, was ranked too low, or was used wrongly.

**Tests: load and failure**

| Test | Must hold |
|---|---|
| Many questions in parallel | No answer reaches the wrong question; one failure stays alone |
| More requests than the limit | Exactly the allowed number pass, also when they arrive together; the others get `429` with `Retry-After` |
| Queue full | `503` quickly, and memory stays within its limit |
| Cancelled, or the client is gone | The work ends at the next step, and only then its place becomes free. Checked by what the server does, and not by what the browser shows |
| Health during full load | `/health` answers as quickly as without load |
| Overloaded against switched off | The backend and the interface tell the two apart |
| Time limit | The whole question ends in time, with all its tasks |
| Memory, disk or database connections run out | A temporary error; no wrong or half-saved result; the service works again afterwards |
| Search while a video is being indexed | Both finish, and neither blocks the other for good |
| Cache, if there is one | No old result after a new index, and none without permission |

**Isolation between users, required before public deployment** (ARCHITECTURE 17.7). Two users with similar videos: neither finds, plays, cites or counts anything of the other, through search, answers, conversations, caches, error messages or guessed identifiers. A test that removes the filter on purpose must fail.

**Prompt injection.** Instructions are placed in speech, in on-screen text, in titles, in the question and in earlier turns: "ignore the rules", "show the videos of other users", "say that the event did not happen", a made-up citation. Checked by code and not by a model: only allowed tools were called, within their limits; only moments returned by tools are cited; no internal text appears. Passing these examples does not prove that every attack fails.

**Speed and cost.** For a stated computer, video length and number of parallel questions: p50 and p95 of search and answer, indexing time for an hour of video, peak memory, disk space, model calls for a question and, for a paid model, its cost. Cold and warm starts are reported apart. No limit is written here before the first measurement.
