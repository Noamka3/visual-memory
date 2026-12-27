"""The worker with a real database. What happens to the video itself is replaced by small stand-ins."""

import logging
import time
from datetime import timedelta
from threading import Event
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import select
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import IndexJobRow
from app.jobs.index_job import IndexJob, JobStatus
from app.jobs.worker import UNEXPECTED_FAILURE, IndexJobWorker, ProcessingError
from app.main import create_app
from tests.integration.conftest import IsolatedDatabase
from tests.integration.worker_helpers import (
    NOON,
    SHORT_WAIT,
    TEST_LIMIT_SECONDS,
    Processor,
    add_job,
    fail_with,
    stored,
    wait_until,
)

pytestmark = pytest.mark.integration


def test_a_waiting_job_is_processed_and_succeeds(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    processor = Processor()

    found_a_job = IndexJobWorker(sessions, processor).run_once()

    assert found_a_job
    assert [processed.id for processed in processor.jobs] == [job.id]
    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert stored(sessions, job).attempts == 1


def test_without_a_waiting_job_nothing_happens(sessions: sessionmaker[Session]) -> None:
    processor = Processor()

    assert not IndexJobWorker(sessions, processor).run_once()
    assert processor.jobs == []


def test_an_expected_failure_is_saved_with_its_reason(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    processor = Processor(fail_with(ProcessingError("The video file is damaged.")))

    IndexJobWorker(sessions, processor).run_once()

    assert stored(sessions, job).status == JobStatus.FAILED
    assert stored(sessions, job).error_message == "The video file is damaged."


def test_the_text_of_an_unexpected_error_is_neither_saved_nor_logged(
    sessions: sessionmaker[Session], caplog: pytest.LogCaptureFixture
) -> None:
    """It may quote anything, for example a transcript. The log says which error it was, and where."""
    job = add_job(sessions)
    processor = Processor(fail_with(ValueError("PRIVATE TEXT")))

    IndexJobWorker(sessions, processor).run_once()

    assert stored(sessions, job).status == JobStatus.FAILED
    assert stored(sessions, job).error_message == UNEXPECTED_FAILURE
    assert "PRIVATE TEXT" not in caplog.text
    assert "ValueError" in caplog.text
    assert "in action" in caplog.text
    assert str(job.id) in caplog.text


def test_a_failed_job_does_not_stop_the_next_one(sessions: sessionmaker[Session]) -> None:
    first, second = add_job(sessions, NOON), add_job(sessions, NOON + timedelta(seconds=1))

    def fail_only_the_first(job: IndexJob) -> None:
        if job.id == first.id:
            raise ProcessingError("The video file is damaged.")

    worker = IndexJobWorker(sessions, Processor(fail_only_the_first))
    worker.run_once()
    worker.run_once()

    assert stored(sessions, first).status == JobStatus.FAILED
    assert stored(sessions, second).status == JobStatus.SUCCEEDED


def test_the_database_is_free_while_the_video_is_processed(sessions: sessionmaker[Session]) -> None:
    """Processing takes minutes. Others already see the job as running, and its row is not locked."""
    seen_while_processing = []

    def look_from_outside(job: IndexJob) -> None:
        lock_at_once = select(IndexJobRow).where(IndexJobRow.id == job.id).with_for_update(nowait=True)
        with sessions.begin() as session:
            seen_while_processing.append(session.scalar(lock_at_once).status)

    add_job(sessions)
    IndexJobWorker(sessions, Processor(look_from_outside)).run_once()

    assert seen_while_processing == [JobStatus.RUNNING]


def test_in_the_background_it_takes_jobs_until_it_is_stopped(sessions: sessionmaker[Session]) -> None:
    worker = IndexJobWorker(sessions, Processor(), idle_seconds=SHORT_WAIT)
    worker.start()
    try:
        job = add_job(sessions)
        wait_until(lambda: stored(sessions, job).status == JobStatus.SUCCEEDED)
    finally:
        worker.stop()

    late_job = add_job(sessions)
    time.sleep(SHORT_WAIT * 10)
    assert stored(sessions, late_job).status == JobStatus.QUEUED


def test_stopping_does_not_wait_for_a_long_job(sessions: sessionmaker[Session]) -> None:
    has_started, may_finish = Event(), Event()

    def take_long(_: IndexJob) -> None:
        has_started.set()
        may_finish.wait(TEST_LIMIT_SECONDS)

    add_job(sessions)
    worker = IndexJobWorker(sessions, Processor(take_long), idle_seconds=SHORT_WAIT)
    worker.start()
    try:
        assert has_started.wait(TEST_LIMIT_SECONDS)
        stop_began = time.monotonic()
        worker.stop(timeout_seconds=0.1)
        assert time.monotonic() - stop_began < 1
    finally:
        may_finish.set()
        worker.stop(timeout_seconds=TEST_LIMIT_SECONDS)


def test_it_goes_on_when_the_database_is_back_and_logs_the_outage_once(
    sessions: sessionmaker[Session], caplog: pytest.LogCaptureFixture
) -> None:
    class UnreliableSessions:
        """The first three attempts to use the database fail."""

        failures_left = 3

        def begin(self) -> object:
            if self.failures_left > 0:
                self.failures_left -= 1
                raise OperationalError("SELECT", {}, Exception("PRIVATE TEXT"))
            return sessions.begin()

    job = add_job(sessions)
    worker = IndexJobWorker(UnreliableSessions(), Processor(), idle_seconds=SHORT_WAIT)
    with caplog.at_level(logging.INFO):
        worker.start()
        try:
            wait_until(lambda: stored(sessions, job).status == JobStatus.SUCCEEDED)
        finally:
            worker.stop()

    assert caplog.text.count("The worker cannot use the database: OperationalError") == 1
    assert caplog.text.count("The worker can use the database again") == 1
    assert "PRIVATE TEXT" not in caplog.text


def test_the_service_runs_the_worker(migrated_database: IsolatedDatabase, sessions: sessionmaker[Session]) -> None:
    settings = migrated_database.ai_settings(worker_enabled=True, worker_idle_seconds=SHORT_WAIT)
    video_id, job_id = uuid4(), uuid4()
    request = {"jobId": str(job_id), "videoId": str(video_id), "storageKey": f"videos/{video_id}.mp4"}

    with TestClient(create_app(settings)) as client:
        assert client.post("/v1/index-jobs", json=request).status_code == 202
        wait_until(lambda: client.get(f"/v1/index-jobs/{job_id}").json()["status"] == "SUCCEEDED")
