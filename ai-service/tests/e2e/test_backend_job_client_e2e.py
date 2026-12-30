"""The backend's client for jobs, taken from its jar, against the real ai-service and a real database."""

import subprocess
from dataclasses import dataclass
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from sqlalchemy.orm import Session, sessionmaker

from tests.conftest import leaked_secrets, unused_local_port
from tests.e2e.conftest import (
    PROBE_SECONDS,
    add_running_job,
    ai_service,
    base_environment,
    digest,
    find_java,
    secrets_of,
)
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

PROBE = Path(__file__).parent / "java" / "JobClientProbe.java"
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


@pytest.fixture
def backend_client(backend_class_path: str, ai_service_port: int) -> BackendClient:
    return BackendClient(backend_class_path, ai_service_port)


def add_job(sessions: sessionmaker[Session], jpeg: bytes | None) -> tuple[UUID, UUID]:
    job_id, video_id = uuid4(), uuid4()
    add_running_job(sessions, job_id, video_id, jpeg)
    return job_id, video_id


def test_the_backend_understands_every_answer_of_the_ai_service(
    backend_client: BackendClient,
    ai_service_sessions: sessionmaker[Session],
    isolated_database: IsolatedDatabase,
    tmp_path: Path,
) -> None:
    with_picture = add_job(ai_service_sessions, LARGEST_JPEG)
    without_picture = add_job(ai_service_sessions, None)
    job_with_a_wrong_video = (with_picture[0], without_picture[1])
    log = tmp_path / "ai-service.log"

    with ai_service(
        backend_client.ai_service_port, isolated_database.host, isolated_database.port, isolated_database, log
    ) as service:
        answers = backend_client.ask(
            with_picture,
            without_picture,
            job_with_a_wrong_video,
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
