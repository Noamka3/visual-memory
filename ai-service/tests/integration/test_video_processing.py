"""From a request to its result: the real service, database and ffprobe, with made-up videos."""

import os
import time
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy.orm import Session, sessionmaker

from app.indexing.external_program import RequiredProgramMissingError, find_required_program
from app.indexing.pipeline import IndexingPipeline
from app.indexing.video_files import FILE_MISSING, VideoFiles
from app.indexing.video_probe import DAMAGED, VideoProbe
from app.jobs.index_job import JobStatus
from app.jobs.worker import IndexJobWorker
from app.main import create_app
from tests.indexing.media import make_silent_video
from tests.integration.conftest import IsolatedDatabase
from tests.integration.worker_helpers import SHORT_WAIT, add_job, stored, wait_until

pytestmark = pytest.mark.integration


@pytest.fixture
def storage(tmp_path: Path) -> Path:
    (tmp_path / "storage" / "videos").mkdir(parents=True)
    return tmp_path / "storage"


@contextmanager
def running_service(database: IsolatedDatabase, storage: Path, **settings: object) -> Iterator[TestClient]:
    all_settings = {"worker_enabled": True, "worker_idle_seconds": SHORT_WAIT, "video_storage_dir": storage, **settings}
    with TestClient(create_app(database.ai_settings(**all_settings))) as client:
        yield client


def send_job(client: TestClient) -> tuple[str, str]:
    """Returns the job's address and the video's storage key."""
    video_id, job_id = uuid4(), uuid4()
    storage_key = f"videos/{video_id}.mp4"
    request = {"jobId": str(job_id), "videoId": str(video_id), "storageKey": storage_key}
    assert client.post("/v1/index-jobs", json=request).status_code == 202
    return f"/v1/index-jobs/{job_id}", storage_key


def finished(client: TestClient, address: str) -> dict:
    wait_until(lambda: client.get(address).json()["status"] in ("SUCCEEDED", "FAILED"))
    return client.get(address).json()


def test_bad_videos_fail_with_a_reason_and_the_next_one_succeeds(
    migrated_database: IsolatedDatabase,
    sessions: sessionmaker[Session],
    storage: Path,
    caplog: pytest.LogCaptureFixture,
) -> None:
    good_video = make_silent_video(storage / "example.mp4").read_bytes()

    # The worker is started only after all jobs wait, so that the order is certain.
    with running_service(migrated_database, storage, worker_enabled=False) as client:
        missing, _ = send_job(client)
        damaged, damaged_key = send_job(client)
        good, good_key = send_job(client)
    (storage / damaged_key).write_bytes(good_video[:1000])
    (storage / good_key).write_bytes(good_video)

    with caplog.at_level("DEBUG"), running_service(migrated_database, storage) as client:
        good_answer = finished(client, good)
        missing_answer = client.get(missing).json()
        damaged_answer = client.get(damaged).json()

    assert (missing_answer["status"], missing_answer["error"]) == ("FAILED", FILE_MISSING)
    assert (damaged_answer["status"], damaged_answer["error"]) == ("FAILED", DAMAGED)
    assert damaged_answer["currentStep"] == "probe"
    assert (good_answer["status"], good_answer["durationMs"], good_answer["error"]) == ("SUCCEEDED", 2000, None)
    everything_said = caplog.text + str([missing_answer, damaged_answer, good_answer])
    for private in (str(storage), damaged_key, good_key, "h264", "moov"):
        assert private not in everything_said


def test_a_shutdown_during_ffprobe_puts_the_job_back(
    migrated_database: IsolatedDatabase, sessions: sessionmaker[Session], storage: Path, tmp_path: Path
) -> None:
    started = tmp_path / "started"
    slow_ffprobe = tmp_path / "slow-ffprobe"
    slow_ffprobe.write_text(f"#!/bin/sh\necho $$ > {started}\nexec /bin/sleep 60\n")
    slow_ffprobe.chmod(0o755)
    job = add_job(sessions)
    (storage / job.storage_key).write_bytes(b"video")

    with running_service(migrated_database, storage, ffprobe_program=str(slow_ffprobe)):
        wait_until(lambda: started.exists() and started.read_text().endswith("\n"))
        shutdown_began = time.monotonic()

    assert time.monotonic() - shutdown_began < 3
    assert stored(sessions, job) == job, "the job waits again, and the attempt does not count"
    with pytest.raises(ProcessLookupError):
        os.kill(int(started.read_text()), 0)


def test_the_service_does_not_start_without_ffprobe(migrated_database: IsolatedDatabase) -> None:
    with pytest.raises(RequiredProgramMissingError):
        create_app(migrated_database.ai_settings(worker_enabled=True, ffprobe_program="no-such-ffprobe"))


def test_without_a_worker_ffprobe_is_not_needed(migrated_database: IsolatedDatabase) -> None:
    create_app(migrated_database.ai_settings(worker_enabled=False, ffprobe_program="no-such-ffprobe"))


def test_a_storage_that_comes_back_does_not_cost_the_video(sessions: sessionmaker[Session], tmp_path: Path) -> None:
    storage = tmp_path / "storage"
    job = add_job(sessions)
    probe = VideoProbe(find_required_program("ffprobe"), 30, 300)
    worker = IndexJobWorker(sessions, IndexingPipeline(VideoFiles(storage), probe), retry_delay_seconds=0)

    worker.run_once()
    assert stored(sessions, job).status == JobStatus.QUEUED

    (storage / "videos").mkdir(parents=True)
    make_silent_video(storage / job.storage_key)
    worker.run_once()
    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert stored(sessions, job).duration_ms == 2000
