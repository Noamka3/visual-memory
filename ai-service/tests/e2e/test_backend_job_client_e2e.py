"""The backend's client for jobs, taken from its jar, against the real ai-service and a real database."""

import subprocess
from collections.abc import Iterator
from dataclasses import dataclass, replace
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from alembic import command
from sqlalchemy import delete
from sqlalchemy.orm import Session, sessionmaker

from app.db.engine import create_application_engine, create_db_engine
from app.db.migrations import MIGRATION_SEARCH_PATH
from app.db.models import IndexJobRow
from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.thumbnail_repository import ThumbnailRepository
from tests.conftest import leaked_secrets, unused_local_port
from tests.e2e.conftest import ai_service, base_environment, digest, find_backend_jar, find_java, secrets_of
from tests.integration.conftest import IsolatedDatabase, alembic_config
from tests.integration.worker_helpers import NOON

pytestmark = pytest.mark.e2e

PROBE = Path(__file__).parent / "java" / "JobClientProbe.java"
PROBE_SECONDS = 60
LARGEST_JPEG = b"\xff\xd8\xff" + b"a" * (1_000_000 - 5) + b"\xff\xd9"


@dataclass(frozen=True)
class BackendClient:
    """Runs the probe with the classes of the backend's jar."""

    class_path: str
    ai_service_port: int

    def ask(self, *jobs: tuple[UUID, UUID]) -> list[str]:
        finished = subprocess.run(
            [find_java(), "-cp", self.class_path, str(PROBE), *(f"{job_id}:{video_id}" for job_id, video_id in jobs)],
            env=base_environment() | {"AI_SERVICE_BASE_URL": f"http://127.0.0.1:{self.ai_service_port}"},
            capture_output=True,
            text=True,
            timeout=PROBE_SECONDS,
            check=False,
        )
        assert finished.returncode == 0, finished.stderr[-2000:]
        lines = finished.stdout.splitlines()
        return [line.removeprefix("PROBE ") for line in lines if line.startswith("PROBE ")]


@pytest.fixture(scope="module")
def backend_client(tmp_path_factory: pytest.TempPathFactory, ai_service_port: int) -> BackendClient:
    """The jar holds other jars, which Java can only use after they are taken out."""
    directory = tmp_path_factory.mktemp("backend-classes")
    jar = find_backend_jar()
    extract = [find_java(), "-Djarmode=tools", "-jar", str(jar), "extract", "--destination", str(directory)]
    subprocess.run([*extract, "--force"], check=True, capture_output=True, timeout=PROBE_SECONDS)
    return BackendClient(f"{directory / jar.name}:{directory / 'lib'}/*", ai_service_port)


@pytest.fixture
def sessions(isolated_database: IsolatedDatabase) -> Iterator[sessionmaker[Session]]:
    migrations = create_db_engine(isolated_database.ai_settings(), search_path=MIGRATION_SEARCH_PATH)
    with migrations.begin() as connection:
        command.upgrade(alembic_config(connection), "head")
    migrations.dispose()
    engine = create_application_engine(isolated_database.ai_settings())
    session_factory = sessionmaker(engine)
    yield session_factory
    with session_factory.begin() as session:
        session.execute(delete(IndexJobRow))
    engine.dispose()


def add_running_job(sessions: sessionmaker[Session], jpeg: bytes | None) -> IndexJob:
    video_id = uuid4()
    waiting = IndexJob.queued(uuid4(), video_id, f"videos/{video_id}.mp4", NOON)
    with sessions.begin() as session:
        repository = IndexJobRepository(session)
        repository.add_if_absent(waiting)
        running = repository.claim_next(NOON)
        repository.save_if_running(replace(running, duration_ms=734_167, current_step="speech"))
        if jpeg is not None:
            ThumbnailRepository(session).save(waiting.id, jpeg)
    return waiting


def test_the_backend_understands_every_answer_of_the_ai_service(
    backend_client: BackendClient, sessions: sessionmaker[Session], isolated_database: IsolatedDatabase, tmp_path: Path
) -> None:
    with_picture = add_running_job(sessions, LARGEST_JPEG)
    without_picture = add_running_job(sessions, None)
    log = tmp_path / "ai-service.log"

    with ai_service(
        backend_client.ai_service_port, isolated_database.host, isolated_database.port, isolated_database, log
    ) as service:
        answers = backend_client.ask(
            (with_picture.id, with_picture.video_id),
            (without_picture.id, without_picture.video_id),
            (with_picture.id, without_picture.video_id),
            (uuid4(), uuid4()),
        )
        assert leaked_secrets(service.log(), secrets_of(isolated_database)) == []

    size, sha256 = digest(LARGEST_JPEG)
    assert answers == [
        f"RUNNING speech 734167 true | {size} {sha256}",
        "RUNNING speech 734167 false | none",
        # The thumbnail has no identity of its own, so only the state notices another video.
        f"AiServiceInvalidResponseException | {size} {sha256}",
        "AiServiceJobUnknownException | AiServiceJobUnknownException",
    ]
    assert "Unsupported upgrade request" not in log.read_text()


def test_the_backend_notices_a_database_that_is_away_and_a_service_that_is_away(
    backend_client: BackendClient, isolated_database: IsolatedDatabase, tmp_path: Path
) -> None:
    job = (uuid4(), uuid4())

    log = tmp_path / "ai-service.log"
    with ai_service(backend_client.ai_service_port, "127.0.0.1", unused_local_port(), isolated_database, log):
        without_database = backend_client.ask(job)
    without_service = backend_client.ask(job)

    assert without_database == ["AiServiceUnavailableException | AiServiceUnavailableException"]
    assert without_service == ["AiServiceUnavailableException | AiServiceUnavailableException"]
