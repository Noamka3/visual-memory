# Running the Tests

All test suites are self-contained. They never use the development database or the repository's `.env`. Every run that needs PostgreSQL starts a throwaway Testcontainers database (`pgvector/pgvector:0.8.2-pg17`), initialized with the same scripts as `infra/postgres` and with random credentials that exist only for that run. No secrets have to be provided, locally or in CI.

## Requirements

| Tool | Needed for | Notes |
|------|------------|-------|
| Docker (daemon running, reachable by the current user) | backend integration tests, ai-service integration and E2E tests | Testcontainers pulls the pinned image on first use |
| Java 21 | backend tests, E2E | Maven itself comes from the wrapper (`./mvnw`) |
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
# ai-service: unit + integration (default selection; E2E is excluded)
(cd ai-service && uv run pytest)
# ai-service: unit tests only (no Docker)
(cd ai-service && uv run pytest -m "not integration")

# End-to-end: build the backend jar, then run the E2E tests
(cd backend && ./mvnw -q -DskipTests package)
(cd ai-service && uv run pytest -m e2e)
```

## Video storage in tests

- **Unit tests** of `LocalVideoFileStorage` use JUnit's `@TempDir`.
- **Spring tests** get `app.video-storage.dir=${java.io.tmpdir}/visual-memory-tests/<random uuid>` from `backend/src/test/resources/config/application.properties`. That file is only on the test classpath and overrides the main configuration. `BackendApplicationTests` fails if a test context points anywhere else. Each context leaves an empty directory there; it is safe to delete.
- **Permission tests** (an unwritable `.incoming/` or `videos/`) are skipped when the tests run as `root`, as in the Linux container command below, because root ignores file permissions. They run on macOS and in CI.
- **Not covered by tests:** a `FileChannel` that writes only part of a buffer. `FileChannel` cannot be replaced in a test, so the loop in `writeFully` is checked by reading the code only. A hard-link failure across two filesystems cannot be tested either; the startup probe is there for that case. For the same reason, no test notices if the probe links inside one directory instead of from `.incoming/` into `videos/`: the deliberate-defect check confirmed this, so that detail is checked by reading the code.
- **Time limit:** `LocalVideoFileStorageTest` has a class-level `@Timeout` in a separate thread. A broken size check can loop forever, and without the limit the suite would hang instead of failing (found by the deliberate-defect check).

## Upload service tests

- **`UploadVideoServiceIntegrationTest`** builds the service by hand from the real beans (Testcontainers database) and a `LocalVideoFileStorage` in `@TempDir`, wrapping one collaborator per test to inject a failure: a repository that throws, a storage whose delete fails, a transaction manager whose commit commits and then throws. Its `SpringBean` tests use the real wired bean.
- **Connection measurement:** the test that proves no connection is held during the file write reads the Hikari pool's active connections. The class sets its own `spring.datasource.hikari.pool-name`, which gives it its own Spring context and pool, so no other test class uses that pool; the test asserts the pool name and checks that the count is positive during the inserts (a control that the measurement works). Keep that property unique to the class.
- **Connection timeout:** the class also sets `spring.datasource.hikari.connection-timeout=2000`. A defect that leaves transactions open exhausts the pool; with the default 30 seconds per test the suite hangs instead of failing (found by the deliberate-defect check). Keep it.
- **Not covered by a real database failure:** a COMMIT that fails inside PostgreSQL (for example a deferred constraint) is simulated with a wrapped transaction manager; the schema has no deferred constraints.

## End-to-end tests

`ai-service/tests/e2e/` checks the backend jar, the ai-service and an isolated database together. It lives in the ai-service test tree because it reuses that tree's Testcontainers setup, the database bootstrap and the stalling TCP proxy, along with the pinned Python dependencies. It needs no extra tooling.

What a run does:

1. Starts an isolated PostgreSQL container and runs the role/schema bootstrap.
2. Starts the backend jar (`java -jar`, from `JAVA_HOME` or `PATH`) on a free loopback port, with the container's `backend_app` credentials.
3. Starts the ai-service from the checkout (`python -m uvicorn app.main:create_app --factory`, with the project's interpreter) on a free loopback port.
4. Checks these scenarios:
   - **healthy stack:** the backend's `ai-service`, readiness and root health groups are `UP`;
   - **database hangs mid-query:** a TCP proxy stops forwarding after the first query. Python readiness returns `503` and the backend's `ai-service` group returns `DOWN`, both within the 3 s budget (+0.5 s margin). Backend liveness is unaffected, the stalled connections are released, and the backend logs no transport failure;
   - **ai-service stopped:** the `ai-service` group is `DOWN`, while liveness and readiness stay `UP`.
5. Scans all logs for the run's random passwords.

Details:

- **Child process environment:** the child processes get only `PATH`, `HOME`, `JAVA_HOME`, `TMPDIR`, `LANG` and `SYSTEMROOT` from the parent environment, plus their test configuration.
- **Video storage:** the backend gets `VIDEO_STORAGE_DIR` set to a fresh pytest temporary directory, never the development `data/storage`. Without it, the default `../data/storage` would resolve from the backend's working directory (`ai-service/`) to the development directory. `test_backend_video_storage_e2e.py` checks that the backend prepared and logged that directory.
- **Logs:** written to pytest's temporary directory (`--basetemp` to choose it).
- **Backend jar:** found as the single `backend/target/backend-*.jar`. Set `E2E_BACKEND_JAR` to use another one; a missing jar fails the run with a clear message.
- **Ports:** only loopback ports chosen at runtime, so the run does not clash with services already running on 8080/8000.

## Running the Python suite on Linux locally

CI runs on Linux, and some socket behavior differs from macOS. To reproduce CI before pushing, run the suite in an Ubuntu 24.04 container. Mount the repository read-only at the same path (Testcontainers bind-mounts `infra/postgres` by host path), and keep the virtualenv inside the container:

```bash
# image: ubuntu:24.04 + the uv binary of the version pinned in CI
cat > /tmp/Dockerfile.ci-linux <<'DOCKERFILE'
FROM ghcr.io/astral-sh/uv:0.13.16 AS uv
FROM ubuntu:24.04
COPY --from=uv /uv /usr/local/bin/
RUN apt-get update -qq && apt-get install -y -qq ca-certificates && rm -rf /var/lib/apt/lists/*
ENV UV_PROJECT_ENVIRONMENT=/opt/venv PYTHONDONTWRITEBYTECODE=1
DOCKERFILE
docker build -t ci-linux -f /tmp/Dockerfile.ci-linux /tmp

REPO="$(git rev-parse --show-toplevel)"
docker run --rm -v "${REPO}:${REPO}:ro" -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -w "${REPO}/ai-service" ci-linux \
  bash -c 'uv sync --locked -q && uv run --locked pytest -p no:cacheprovider -m "not e2e"'
```

`TESTCONTAINERS_HOST_OVERRIDE` is needed only on Docker Desktop, where sibling containers are reached through `host.docker.internal`. Write `${REPO}` in braces: in zsh, `$REPO:ro` would be read as a `:r` modifier.

The backend suite runs the same way in the official Temurin image (Ubuntu 24.04). The repository is mounted read-only and copied inside the container, so Maven's `target/` stays in the container:

```bash
REPO="$(git rev-parse --show-toplevel)"
docker run --rm -v "${REPO}:/repo:ro" -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal eclipse-temurin:21-jdk-noble \
  bash -c 'mkdir /work && cd /repo && tar --exclude=./backend/target --exclude=./ai-service/.venv --exclude=./.git --exclude=./data -cf - . | tar -xf - -C /work && cd /work/backend && ./mvnw -B verify'
```

Read the result from Maven's final `Tests run:` line. Surefire's per-class `.txt` summaries show `0` for a class whose tests are all in `@Nested` classes; the XML reports list every test case.

**Socket rule for test helpers:** on Linux, `close()` does not wake a thread blocked in `recv()` on the same socket. While that call is in progress, it does not even send a FIN. On macOS it does both. Code that must release a blocked reader calls `shutdown(SHUT_RDWR)` first:
- `ConnectionDeadline` does this in production code.
- The stalling proxy does it in the tests.

Writing to a socket whose peer was shut down raises `BrokenPipeError` on Linux, while macOS accepts it silently. If a test hangs, pytest dumps every thread's stack after `faulthandler_timeout` (120 s, `pyproject.toml`).

## Keeping credentials out of reports and logs

Test passwords are random per run, so no pattern scan can recognize them. The tests keep them out of anything that is kept or uploaded:

- Leak checks use `leaked_secrets(text, secrets) == []` (in `tests/conftest.py`) instead of `secret not in text`. A failing assertion then shows only positions, never the secret.
- E2E service logs are redacted (`[REDACTED]`) when each process stops. The leak assertions run on the original log before redaction.
- pytest JUnit reports are written with `junit_logging=no`, so captured logs are not included.

In CI, `.github/scripts/check-no-credentials.sh` is the second line of defence. It scans reports and logs for structured credentials (key=value secrets, credentials in URLs, private keys, tokens) before upload. You can run it locally on any path, e.g. `.github/scripts/check-no-credentials.sh backend/target/surefire-reports`.

## Continuous integration

The workflow runs exactly the commands above; see the CI section of the [README](../README.md). Verified locally:
- the job commands were run in sequence;
- the workflow was checked with actionlint;
- the scan script was tested with both BSD and GNU grep.

The first run on a GitHub runner exposed the two macOS/Linux differences described above. Both are fixed and were verified in the Ubuntu 24.04 container.
