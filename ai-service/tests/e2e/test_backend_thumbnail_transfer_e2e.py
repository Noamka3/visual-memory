"""A thumbnail on its whole way: from the real ai-service, through the backend's own classes, into its database.

The backend program is also killed (SIGKILL) just before and just after the commit.
"""

import subprocess
import threading
import urllib.request
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from sqlalchemy import Engine, text
from sqlalchemy.orm import Session, sessionmaker

from tests.conftest import leaked_secrets
from tests.e2e.conftest import (
    PROBE_SECONDS,
    RunningService,
    add_running_job,
    ai_service,
    base_environment,
    digest,
    find_java,
    secrets_of,
)
from tests.e2e.video_api import MP4_HEADER, multipart, upload
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

PROBE = Path(__file__).parent / "java" / "ThumbnailTransferProbe.java"
LARGEST_JPEG = b"\xff\xd8\xff" + b"a" * (1_000_000 - 5) + b"\xff\xd9"
SMALL_JPEG = b"\xff\xd8\xff" + b"b" * 100 + b"\xff\xd9"


@dataclass(frozen=True)
class BackendProgram:
    """Takes over one thumbnail with the classes of the backend's jar, in a process of its own."""

    class_path: str
    ai_service_port: int
    storage_dir: Path
    database: IsolatedDatabase

    def transfer(self, job_id: UUID, video_id: UUID) -> str:
        with self._started(job_id, video_id, "nowhere") as process:
            answer = self._answer_of(process)
            assert leaked_secrets(process.stdout.read(), secrets_of(self.database)) == []
        assert process.returncode == 0
        return answer

    def transfer_and_be_killed(self, job_id: UUID, video_id: UUID, stop: str) -> None:
        with self._started(job_id, video_id, stop) as process:
            assert self._answer_of(process) == "stopped"
            process.kill()

    @contextmanager
    def _started(self, job_id: UUID, video_id: UUID, stop: str) -> Iterator[subprocess.Popen[str]]:
        process = subprocess.Popen(
            [find_java(), "-cp", self.class_path, str(PROBE), str(job_id), str(video_id), stop],
            env=base_environment()
            | {
                "DB_HOST": self.database.host,
                "DB_PORT": str(self.database.port),
                "BACKEND_DB_PASSWORD": self.database.backend_password,
                "AI_SERVICE_BASE_URL": f"http://127.0.0.1:{self.ai_service_port}",
                "VIDEO_STORAGE_DIR": str(self.storage_dir),
            },
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        # Reading the output has no time limit of its own. It ends when the program does.
        time_limit = threading.Timer(PROBE_SECONDS, process.kill)
        time_limit.start()
        try:
            yield process
            process.wait()
        finally:
            time_limit.cancel()
            process.kill()
            process.wait()
            process.stdout.close()

    def _answer_of(self, process: subprocess.Popen[str]) -> str:
        """Reads until the program says something, or has ended."""
        output = ""
        for line in process.stdout:
            output += line
            if line.startswith("PROBE "):
                assert leaked_secrets(output, secrets_of(self.database)) == []
                return line.removeprefix("PROBE ").strip()
        pytest.fail(f"the program gave no answer, exit code {process.wait()}", pytrace=False)


@pytest.fixture
def program(
    backend_class_path: str, ai_service_port: int, tmp_path: Path, isolated_database: IsolatedDatabase
) -> BackendProgram:
    # The program needs no storage. If it used this directory, the backend's rules would stop it.
    return BackendProgram(backend_class_path, ai_service_port, tmp_path / "unused-storage", isolated_database)


@pytest.fixture
def running_ai_service(
    ai_service_port: int,
    ai_service_sessions: sessionmaker[Session],
    isolated_database: IsolatedDatabase,
    tmp_path: Path,
) -> Iterator[RunningService]:
    log = tmp_path / "ai-service.log"
    database = isolated_database
    with ai_service(ai_service_port, database.host, database.port, database, log) as service:
        yield service


@pytest.fixture
def uploaded(backend: RunningService) -> Iterator[tuple[UUID, UUID]]:
    """The ids of a video and its job, both made by the real backend. It deletes them again."""
    content = multipart("Lecture", "lecture.mp4", "video/mp4", MP4_HEADER + bytes(8192))
    status, _, body = upload(backend.base_url, content)
    assert status == 201
    video_id, job_id = UUID(str(body["videoId"])), UUID(str(body["jobId"]))
    yield video_id, job_id
    request = urllib.request.Request(f"{backend.base_url}/api/v1/videos/{video_id}", method="DELETE")
    with urllib.request.urlopen(request, timeout=15) as response:
        assert response.status == 204


def add_newer_job(admin_engine: Engine, video_id: UUID) -> UUID:
    """The backend cannot process a video again yet (step 2.17), so the test adds the second job."""
    job_id = uuid4()
    with admin_engine.begin() as connection:
        connection.execute(
            text(
                "INSERT INTO core.ingestion_jobs (id, video_id, status, created_at, updated_at) "
                "VALUES (:id, :video_id, 'FAILED', now(), now())"
            ),
            {"id": job_id, "video_id": video_id},
        )
    return job_id


def stored_picture(admin_engine: Engine, video_id: UUID) -> tuple[UUID, tuple[int, str]]:
    with admin_engine.connect() as connection:
        query = text("SELECT job_id, jpeg FROM core.video_thumbnails WHERE video_id = :id")
        row = connection.execute(query, {"id": video_id}).one()
    return row.job_id, digest(bytes(row.jpeg))


def test_the_picture_arrives_unchanged_and_only_once(
    program: BackendProgram,
    running_ai_service: RunningService,
    uploaded: tuple[UUID, UUID],
    ai_service_sessions: sessionmaker[Session],
    admin_engine: Engine,
) -> None:
    video_id, job_id = uploaded
    add_running_job(ai_service_sessions, job_id, video_id, LARGEST_JPEG)

    assert program.transfer(job_id, video_id) == "transferred true"
    assert program.transfer(job_id, video_id) == "transferred false"

    assert not program.storage_dir.exists()
    assert stored_picture(admin_engine, video_id) == (job_id, digest(LARGEST_JPEG))


@pytest.mark.parametrize(
    ("stop", "is_stored", "next_answer"),
    [("before-commit", False, "transferred true"), ("after-commit", True, "transferred false")],
)
def test_a_killed_backend_leaves_the_old_or_the_new_picture_and_the_next_transfer_completes_it(
    program: BackendProgram,
    running_ai_service: RunningService,
    uploaded: tuple[UUID, UUID],
    ai_service_sessions: sessionmaker[Session],
    admin_engine: Engine,
    stop: str,
    is_stored: bool,
    next_answer: str,
) -> None:
    video_id, first_job_id = uploaded
    add_running_job(ai_service_sessions, first_job_id, video_id, SMALL_JPEG)
    program.transfer(first_job_id, video_id)
    second_job_id = add_newer_job(admin_engine, video_id)
    add_running_job(ai_service_sessions, second_job_id, video_id, LARGEST_JPEG)
    old_picture = (first_job_id, digest(SMALL_JPEG))
    new_picture = (second_job_id, digest(LARGEST_JPEG))

    program.transfer_and_be_killed(second_job_id, video_id, stop)
    assert stored_picture(admin_engine, video_id) == (new_picture if is_stored else old_picture)

    assert program.transfer(second_job_id, video_id) == next_answer
    assert stored_picture(admin_engine, video_id) == new_picture
