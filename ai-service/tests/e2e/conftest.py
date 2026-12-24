"""Processes for the backend <-> ai-service <-> PostgreSQL end-to-end tests.

Everything runs locally and in isolation: a throwaway Testcontainers database with random
credentials, the backend jar and the ai-service on free ports. No development database,
no .env and no machine-specific paths. Logs go to pytest's temporary directory.
"""

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path

import pytest

from tests.conftest import unused_local_port
from tests.integration.conftest import IsolatedDatabase, isolated_database  # noqa: F401  (shared session fixture)

AI_SERVICE_DIR = Path(__file__).resolve().parents[2]
BACKEND_TARGET_DIR = AI_SERVICE_DIR.parent / "backend" / "target"
BACKEND_JAR_VARIABLE = "E2E_BACKEND_JAR"
BACKEND_STARTUP_SECONDS = 120
AI_SERVICE_STARTUP_SECONDS = 30
STOP_SECONDS = 15
POLL_SECONDS = 0.25
# Only what the child processes need to run; never credentials from the parent environment.
INHERITED_VARIABLES = ("PATH", "HOME", "JAVA_HOME", "TMPDIR", "LANG", "SYSTEMROOT")


@dataclass(frozen=True)
class RunningService:
    base_url: str
    log_path: Path

    def log(self) -> str:
        return self.log_path.read_text(encoding="utf-8", errors="replace")


REQUEST_ID = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
"""The shape of the backend's request identifier (X-Request-ID): a random (version 4) UUID."""


@dataclass(frozen=True)
class LogEvent:
    """One line of the backend's log: an ECS JSON object (logging.structured.format.console=ecs)."""

    fields: dict

    def field(self, name: str) -> str | None:
        """A string field by its dotted ECS name, such as "http.request.id"; None if absent."""
        value: object = self.fields
        for key in name.split("."):
            value = value.get(key) if isinstance(value, dict) else None
        return value if isinstance(value, str) else None

    @property
    def level(self) -> str | None:
        return self.field("log.level")

    @property
    def logger(self) -> str | None:
        return self.field("log.logger")

    @property
    def message(self) -> str:
        return self.field("message") or ""

    @property
    def request_id(self) -> str | None:
        return self.field("http.request.id")


def json_object(line: str) -> dict | None:
    """The line parsed as a JSON object, or None if it is not one."""
    try:
        value = json.loads(line)
    except ValueError:
        return None
    return value if isinstance(value, dict) else None


def log_lines(log: str) -> list[str]:
    """The lines of a log.

    Only line feeds end a line: the JSON writer leaves U+2028 and U+2029 unescaped, and
    str.splitlines() would cut an event in two at them.
    """
    return [line.removesuffix("\r") for line in log.split("\n")]


def log_events(log: str) -> list[LogEvent]:
    """The backend's log events, in the order they were written."""
    objects = (json_object(line) for line in log_lines(log))
    events = [LogEvent(fields) for fields in objects if fields is not None]
    return [event for event in events if event.level is not None]


def searchable_log(log: str) -> str:
    """The log as written, then every string value decoded from its JSON lines.

    What must never be logged is looked for here: a value escaped inside a JSON string is found as
    well as text written outside the log.
    """
    values: list[str] = []
    for line in log_lines(log):
        fields = json_object(line)
        if fields is not None:
            values.extend(strings_in(fields))
    return "\n".join([log, *values])


def non_event_lines(log: str) -> list[int]:
    """The numbers of the non-blank lines that are not backend log events."""
    numbers = []
    for number, line in enumerate(log_lines(log), 1):
        fields = json_object(line)
        if line.strip() and (fields is None or LogEvent(fields).level is None):
            numbers.append(number)
    return numbers


def strings_in(value: object) -> list[str]:
    if isinstance(value, str):
        return [value]
    children = value.values() if isinstance(value, dict) else value if isinstance(value, list) else []
    return [text for child in children for text in strings_in(child)]


def digest(content: bytes) -> tuple[int, str]:
    """Length and SHA-256 of a content, compared instead of the bytes themselves.

    On CI pytest explains a failed comparison with a full diff of both operands, which for two
    different contents of a few hundred kilobytes takes longer than the job's time limit.
    """
    return len(content), hashlib.sha256(content).hexdigest()


def secrets_of(database: IsolatedDatabase) -> tuple[str, ...]:
    return (database.admin_password, database.ai_password, database.backend_password)


def base_environment() -> dict[str, str]:
    return {name: os.environ[name] for name in INHERITED_VARIABLES if name in os.environ}


@dataclass(frozen=True)
class HttpResult:
    status: int  # 0 when no HTTP response was received
    body: object
    elapsed: float
    request_ids: tuple[str, ...] = ()  # every X-Request-ID header of the response


def http_get(url: str, timeout: float = 15, headers: dict[str, str] | None = None) -> HttpResult:
    """GET returning status, parsed JSON body (or None) and elapsed time; never raises for HTTP errors."""
    started = time.monotonic()
    request = urllib.request.Request(url, headers=headers or {})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:  # noqa: S310 (fixed local URLs)
            status, received, raw = response.status, response.headers, response.read()
    except urllib.error.HTTPError as error:
        status, received, raw = error.code, error.headers, error.read()
    except OSError:
        return HttpResult(0, None, time.monotonic() - started)
    try:
        body = json.loads(raw)
    except ValueError:
        body = None
    return HttpResult(status, body, time.monotonic() - started, tuple(received.get_all("X-Request-ID") or ()))


def wait_until_up(url: str, seconds: float, process: subprocess.Popen) -> None:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"process exited with code {process.returncode} before {url} was up")
        if http_get(url, timeout=2).status == 200:
            return
        time.sleep(POLL_SECONDS)
    raise RuntimeError(f"timed out after {seconds}s waiting for {url}")


REDACTED = "[REDACTED]"


def redact(log_path: Path, secrets: tuple[str, ...]) -> None:
    """Replace the run's secrets in a log, so a kept or uploaded log never contains them."""
    text = log_path.read_text(encoding="utf-8", errors="replace")
    for secret in secrets:
        text = text.replace(secret, REDACTED)
    log_path.write_text(text, encoding="utf-8")


@contextmanager
def running(
    command: list[str], *, cwd: Path, env: dict[str, str], log_path: Path, secrets: tuple[str, ...]
) -> Iterator[subprocess.Popen]:
    """Runs a process for the duration of the block; afterwards its log is redacted."""
    with log_path.open("w", encoding="utf-8") as log:
        process = subprocess.Popen(command, cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            yield process
        finally:
            process.terminate()
            try:
                process.wait(timeout=STOP_SECONDS)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            redact(log_path, secrets)


def find_backend_jar() -> Path:
    configured = os.environ.get(BACKEND_JAR_VARIABLE)
    if configured:
        jar = Path(configured)
        if not jar.is_file():
            pytest.fail(f"{BACKEND_JAR_VARIABLE} does not point to a file")
        return jar
    jars = sorted(p for p in BACKEND_TARGET_DIR.glob("backend-*.jar") if not p.name.endswith("-plain.jar"))
    if len(jars) != 1:
        pytest.fail(
            f"expected exactly one backend jar in backend/target, found {len(jars)}; "
            f"build it with './mvnw -DskipTests package' or set {BACKEND_JAR_VARIABLE}"
        )
    return jars[0]


def find_java() -> str:
    java_home = os.environ.get("JAVA_HOME")
    candidate = str(Path(java_home) / "bin" / "java") if java_home else shutil.which("java")
    if not candidate or not Path(candidate).exists():
        pytest.fail("Java 21 is required: set JAVA_HOME or put 'java' on PATH")
    return candidate


@pytest.fixture(scope="module")
def ai_service_port() -> int:
    return unused_local_port()


@pytest.fixture(scope="module")
def video_storage_dir(tmp_path_factory: pytest.TempPathFactory) -> Path:
    """A fresh storage directory per module; the backend never uses the development one."""
    return tmp_path_factory.mktemp("video-storage")


@contextmanager
def backend_jar(
    database: IsolatedDatabase,
    ai_service_port: int,
    storage_dir: Path,
    log_path: Path,
    jvm_options: tuple[str, ...] = (),
) -> Iterator[RunningService]:
    """The packaged backend jar on a free port, with the given storage directory and JVM options."""
    port = unused_local_port()
    env = base_environment() | {
        "DB_HOST": database.host,
        "DB_PORT": str(database.port),
        "BACKEND_DB_PASSWORD": database.backend_password,
        "AI_SERVICE_BASE_URL": f"http://127.0.0.1:{ai_service_port}",
        "VIDEO_STORAGE_DIR": str(storage_dir),
    }
    command = [
        find_java(), *jvm_options, "-jar", str(find_backend_jar()),
        f"--server.port={port}", "--server.address=127.0.0.1",
    ]
    with running(command, cwd=AI_SERVICE_DIR, env=env, log_path=log_path, secrets=secrets_of(database)) as process:
        base_url = f"http://127.0.0.1:{port}"
        wait_until_up(f"{base_url}/actuator/health/liveness", BACKEND_STARTUP_SECONDS, process)
        yield RunningService(base_url, log_path)


@pytest.fixture(scope="module")
def backend(
    isolated_database: IsolatedDatabase,  # noqa: F811
    ai_service_port: int,
    video_storage_dir: Path,
    tmp_path_factory: pytest.TempPathFactory,
) -> Iterator[RunningService]:
    log_path = tmp_path_factory.mktemp("e2e") / "backend.log"
    with backend_jar(isolated_database, ai_service_port, video_storage_dir, log_path) as service:
        yield service


@contextmanager
def ai_service(
    port: int, db_host: str, db_port: int, database: IsolatedDatabase, log_path: Path
) -> Iterator[RunningService]:
    """The ai-service from this checkout, run with the current interpreter (the project's venv)."""
    env = base_environment() | {
        "APP_ENV": "test",
        "DB_HOST": db_host,
        "DB_PORT": str(db_port),
        "AI_DB_PASSWORD": database.ai_password,
    }
    command = [
        sys.executable, "-m", "uvicorn", "app.main:create_app", "--factory",
        "--host", "127.0.0.1", "--port", str(port),
    ]
    with running(command, cwd=AI_SERVICE_DIR, env=env, log_path=log_path, secrets=secrets_of(database)) as process:
        base_url = f"http://127.0.0.1:{port}"
        wait_until_up(f"{base_url}/health", AI_SERVICE_STARTUP_SECONDS, process)
        yield RunningService(base_url, log_path)
