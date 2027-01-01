"""Processes for the backend <-> ai-service <-> PostgreSQL end-to-end tests.

Everything runs locally and in isolation: a throwaway Testcontainers database with random
credentials, the backend jar and the ai-service on free ports. No development database,
no .env and no machine-specific paths. Logs go to pytest's temporary directory.

Two safeguards do not depend on the tests that use these processes. A backend is handed to a
test only after it was seen to use the storage directory and the database it was given
(require_isolation). And when a process stops, its log is searched for the run's secrets as the
process wrote it, before it is redacted (running).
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
import uuid
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass, replace
from pathlib import Path
from tempfile import TemporaryDirectory
from uuid import UUID

import pytest
from alembic import command as alembic_command
from sqlalchemy import create_engine, delete, text
from sqlalchemy.orm import Session, sessionmaker

from app.db.engine import create_application_engine, create_db_engine
from app.db.migrations import MIGRATION_SEARCH_PATH
from app.db.models import IndexJobRow
from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.thumbnail_repository import ThumbnailRepository
from tests.conftest import leaked_secrets, unused_local_port
from tests.integration.conftest import (  # noqa: F401  (shared session fixtures)
    IsolatedDatabase,
    admin_engine,
    alembic_config,
    isolated_database,
)
from tests.integration.worker_helpers import NOON

AI_SERVICE_DIR = Path(__file__).resolve().parents[2]
REPOSITORY_DIR = AI_SERVICE_DIR.parent
BACKEND_TARGET_DIR = REPOSITORY_DIR / "backend" / "target"
BACKEND_JAR_VARIABLE = "E2E_BACKEND_JAR"
FRONTEND_DIR = REPOSITORY_DIR / "frontend"
VITE = FRONTEND_DIR / "node_modules" / "vite" / "bin" / "vite.js"
BACKEND_STARTUP_SECONDS = 120
FRONTEND_STARTUP_SECONDS = 30
AI_SERVICE_STARTUP_SECONDS = 30
STOP_SECONDS = 15
POLL_SECONDS = 0.25
# Only what the child processes need to run; never credentials from the parent environment.
INHERITED_VARIABLES = ("PATH", "HOME", "JAVA_HOME", "TMPDIR", "LANG", "SYSTEMROOT")


@dataclass(frozen=True)
class RunningService:
    base_url: str
    log_path: Path
    process: subprocess.Popen
    session_name: str = ""
    """The name of a backend's sessions in the database."""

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
    """Every string inside a parsed JSON value, at any depth."""
    if isinstance(value, str):
        return [value]
    if isinstance(value, dict):
        children = value.values()
    elif isinstance(value, list):
        children = value
    else:
        return []  # numbers, booleans and null hold no text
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
        with urllib.request.urlopen(request, timeout=timeout) as response:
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
    """Runs a process for the duration of the block.

    Afterwards its log is searched for the secrets as the process wrote it, and then redacted. A
    secret in the log fails the test. The log is redacted first, so it is safe to keep either way,
    and the failure shows no traceback: one would print this function's arguments, the secrets.
    """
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
            written = log_path.read_text(encoding="utf-8", errors="replace")
            leaked = leaked_secrets(searchable_log(written), secrets)
            redact(log_path, secrets)
            if leaked:
                pytest.fail(f"{log_path.name} held secrets of this run (positions {leaked}).", pytrace=False)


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


PROBE_SECONDS = 60


@pytest.fixture(scope="module")
def backend_class_path(tmp_path_factory: pytest.TempPathFactory) -> str:
    """The classes of the backend's jar, for the programs in tests/e2e/java.

    The jar holds other jars, which Java can only use after they are taken out.
    """
    directory = tmp_path_factory.mktemp("backend-classes")
    jar = find_backend_jar()
    extract = [find_java(), "-Djarmode=tools", "-jar", str(jar), "extract", "--destination", str(directory)]
    subprocess.run([*extract, "--force"], check=True, capture_output=True, timeout=PROBE_SECONDS)
    return f"{directory / jar.name}:{directory / 'lib'}/*"


@pytest.fixture
def ai_service_sessions(isolated_database: IsolatedDatabase) -> Iterator[sessionmaker[Session]]:  # noqa: F811
    """The migrated database of the ai-service. Its jobs are removed after the test."""
    migrations = create_db_engine(isolated_database.ai_settings(), search_path=MIGRATION_SEARCH_PATH)
    with migrations.begin() as connection:
        alembic_command.upgrade(alembic_config(connection), "head")
    migrations.dispose()
    engine = create_application_engine(isolated_database.ai_settings())
    session_factory = sessionmaker(engine)
    yield session_factory
    with session_factory.begin() as session:
        session.execute(delete(IndexJobRow))
    engine.dispose()


def add_running_job(sessions: sessionmaker[Session], job_id: UUID, video_id: UUID, jpeg: bytes | None) -> None:
    """A job of the ai-service that is running, with its picture if there is one."""
    with sessions.begin() as session:
        repository = IndexJobRepository(session)
        repository.add_if_absent(IndexJob.queued(job_id, video_id, f"videos/{video_id}.mp4", NOON))
        running_job = repository.claim_next(NOON)
        repository.save_if_running(replace(running_job, duration_ms=734_167, current_step="speech"))
        if jpeg is not None:
            ThumbnailRepository(session).save(job_id, jpeg)


@pytest.fixture(scope="module")
def ai_service_port() -> int:
    return unused_local_port()


@pytest.fixture(scope="module")
def video_storage_dir(tmp_path_factory: pytest.TempPathFactory) -> Path:
    """A fresh storage directory per module; the backend never uses the development one."""
    return tmp_path_factory.mktemp("video-storage")


def require_outside_the_repository(*directories: Path) -> None:
    """Stops the test unless every directory is outside this checkout, which holds the development data."""
    for directory in directories:
        if directory.resolve().is_relative_to(REPOSITORY_DIR):
            pytest.fail("The backend's storage and working directories must be outside the repository.", pytrace=False)


STORAGE_REPORT = "Video storage directory: "


def reported_storage_directories(log: str) -> list[str]:
    """The directory named by the backend's start-up line, once for every time the line was logged."""
    messages = [event.message for event in log_events(log)]
    return [message.removeprefix(STORAGE_REPORT) for message in messages if message.startswith(STORAGE_REPORT)]


def sessions_named(database: IsolatedDatabase, application_name: str) -> int:
    """How many of the database's sessions carry this application name."""
    engine = create_engine(database.admin_url())
    try:
        with engine.connect() as connection:
            count = connection.execute(
                text("SELECT count(*) FROM pg_stat_activity WHERE application_name = :name"),
                {"name": application_name},
            ).scalar_one()
    finally:
        engine.dispose()
    return count


def require_isolation(log: str, storage_dir: Path, sessions: int) -> None:
    """Stops the test unless the backend is seen to use the storage directory and the database it was given.

    log is what the backend has written so far; sessions is how many sessions of this launch the
    isolated database holds.
    """
    if reported_storage_directories(log) != [str(storage_dir.resolve())]:
        pytest.fail("The backend did not report the isolated storage directory; no test may use it.", pytrace=False)
    if sessions == 0:
        pytest.fail("The backend has no session in the isolated database; no test may use it.", pytrace=False)


def forget_other_storage(database: IsolatedDatabase, storage_dir: Path) -> None:
    """Makes the shared database new again for a new storage directory.

    A database belongs to one storage directory, and the backend refuses any other one as long as there
    are videos (ARCHITECTURE §10.5). Most modules share one database, each with a directory of its own.
    """
    if (storage_dir / ".storage-id").exists():
        return
    engine = create_engine(database.admin_url())
    try:
        with engine.begin() as connection:
            was_used = connection.execute(text("SELECT to_regclass('core.video_storage') IS NOT NULL")).scalar_one()
            if was_used:
                tables = "core.videos, core.unattached_files, core.video_storage"
                connection.execute(text(f"TRUNCATE {tables} CASCADE"))
    finally:
        engine.dispose()


@contextmanager
def backend_jar(
    database: IsolatedDatabase,
    ai_service_port: int,
    storage_dir: Path,
    log_path: Path,
    jvm_options: tuple[str, ...] = (),
    environment: dict[str, str] | None = None,
) -> Iterator[RunningService]:
    """The packaged backend jar on a free port, with the given storage directory and JVM options.

    No address is given, so every end-to-end test uses the backend's own default: this computer only.

    It is handed over only after require_isolation has passed, so no request of a test reaches a
    backend that writes anywhere else.
    """
    forget_other_storage(database, storage_dir)
    with launched_backend(database, ai_service_port, storage_dir, log_path, jvm_options, environment) as service:
        wait_until_up(f"{service.base_url}/actuator/health/liveness", BACKEND_STARTUP_SECONDS, service.process)
        require_isolation(service.log(), storage_dir, sessions_named(database, service.session_name))
        yield service


@contextmanager
def launched_backend(
    database: IsolatedDatabase,
    ai_service_port: int,
    storage_dir: Path,
    log_path: Path,
    jvm_options: tuple[str, ...] = (),
    environment: dict[str, str] | None = None,
) -> Iterator[RunningService]:
    """The process of backend_jar, handed over at once: for tests about the start itself."""
    working_dir = log_path.parent
    require_outside_the_repository(storage_dir, working_dir)
    port = unused_local_port()
    session_name = f"e2e-{uuid.uuid4().hex}"
    env = base_environment() | {
        "DB_HOST": database.host,
        "DB_PORT": str(database.port),
        "BACKEND_DB_PASSWORD": database.backend_password,
        "AI_SERVICE_BASE_URL": f"http://127.0.0.1:{ai_service_port}",
        "VIDEO_STORAGE_DIR": str(storage_dir),
    }
    env |= environment or {}
    command = [
        find_java(),
        *jvm_options,
        "-jar",
        str(find_backend_jar()),
        f"--server.port={port}",
        # Names this launch's database sessions, so that they can be told from those of any other jar.
        f"--spring.datasource.hikari.data-source-properties.ApplicationName={session_name}",
    ]
    # Started in a temporary directory: the default storage path is relative (../data/storage), and
    # from a folder of this checkout it is the development storage.
    with running(command, cwd=working_dir, env=env, log_path=log_path, secrets=secrets_of(database)) as process:
        yield RunningService(f"http://127.0.0.1:{port}", log_path, process, session_name)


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
        # These tests check only the health answers. The worker has a database connection of its own.
        "WORKER_ENABLED": "false",
        "EVIDENCE_DIR": str(log_path.parent / "evidence"),
    }
    command = [
        sys.executable,
        "-m",
        "uvicorn",
        "app.main:create_app",
        "--factory",
        "--host",
        "127.0.0.1",
        "--port",
        str(port),
    ]
    with running(command, cwd=AI_SERVICE_DIR, env=env, log_path=log_path, secrets=secrets_of(database)) as process:
        base_url = f"http://127.0.0.1:{port}"
        wait_until_up(f"{base_url}/health", AI_SERVICE_STARTUP_SECONDS, process)
        yield RunningService(base_url, log_path, process)


def vite_command() -> list[str]:
    node = shutil.which("node")
    if node is None or not VITE.is_file():
        pytest.fail("Node.js and the frontend's packages are required: run 'npm ci' in frontend/")
    return [node, str(VITE)]


@pytest.fixture(scope="module")
def frontend_url(
    backend: RunningService,
    isolated_database: IsolatedDatabase,  # noqa: F811
    tmp_path_factory: pytest.TempPathFactory,
) -> Iterator[str]:
    """The frontend of this checkout, built into a temporary directory and served in front of the backend."""
    port = unused_local_port()
    url = f"http://127.0.0.1:{port}"
    vite = vite_command()
    # Not in pytest's directory: CI searches that for credentials, and minified code can look like one.
    with TemporaryDirectory() as site:
        subprocess.run([*vite, "build", "--outDir", site], cwd=FRONTEND_DIR, env=base_environment(), check=True)
        with running(
            [*vite, "preview", "--outDir", site, "--port", str(port)],
            cwd=FRONTEND_DIR,
            env=base_environment() | {"BACKEND_URL": backend.base_url},
            log_path=tmp_path_factory.mktemp("frontend") / "frontend.log",
            secrets=secrets_of(isolated_database),
        ) as process:
            wait_until_up(url, FRONTEND_STARTUP_SECONDS, process)
            yield url
