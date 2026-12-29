"""The worker with a real database. What happens to the video itself is replaced by small stand-ins."""

import io
import logging
import time
from datetime import UTC, datetime, timedelta
from threading import Event

import pytest
from sqlalchemy import select
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import IndexJobRow
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.jobs.index_job import AttemptLimits, IndexJob, JobStatus
from app.jobs.worker import UNEXPECTED_FAILURE, IndexJobWorker
from app.jobs.worker import logger as worker_logger
from app.main import create_app
from app.repositories.index_job_repository import IndexJobRepository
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


def test_a_shutdown_puts_the_job_back_and_does_not_count_the_attempt(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    for _ in range(5):  # more often than a job may be tried
        IndexJobWorker(sessions, Processor(fail_with(ProcessingStoppedError()))).run_once()

    assert stored(sessions, job) == job

    IndexJobWorker(sessions, Processor()).run_once()
    assert stored(sessions, job).status == JobStatus.SUCCEEDED


TEMPORARY_PROBLEM = TemporaryProcessingError("The video storage is not available.")


def test_a_temporary_problem_is_tried_again_until_the_attempts_are_used_up(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    processor = Processor(fail_with(TEMPORARY_PROBLEM))
    worker = IndexJobWorker(
        sessions, processor, attempt_limits=AttemptLimits(without_progress=3), retry_delay_seconds=0
    )

    worker.run_once()
    assert stored(sessions, job).status == JobStatus.QUEUED
    for _ in range(5):
        worker.run_once()

    assert len(processor.jobs) == 3
    assert stored(sessions, job).status == JobStatus.FAILED
    assert stored(sessions, job).error_message == "The video storage is not available."


def test_the_delay_before_the_next_attempt_holds_after_a_restart(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    before = datetime.now(UTC)
    IndexJobWorker(sessions, Processor(fail_with(TEMPORARY_PROBLEM)), retry_delay_seconds=30).run_once()

    after_the_restart = Processor()
    IndexJobWorker(sessions, after_the_restart).run_once()

    assert after_the_restart.jobs == []
    waiting_seconds = (stored(sessions, job).retry_at - before).total_seconds()
    assert waiting_seconds == pytest.approx(30, abs=2)


def test_a_job_that_waits_for_its_next_attempt_does_not_hold_up_the_others(sessions: sessionmaker[Session]) -> None:
    first, second = add_job(sessions, NOON), add_job(sessions, NOON + timedelta(seconds=1))

    def fail_the_first(job: IndexJob) -> None:
        if job.id == first.id:
            raise TEMPORARY_PROBLEM

    worker = IndexJobWorker(sessions, Processor(fail_the_first), idle_seconds=SHORT_WAIT, retry_delay_seconds=0.5)
    worker.start()
    try:
        wait_until(lambda: stored(sessions, second).status == JobStatus.SUCCEEDED)
        assert stored(sessions, first).status == JobStatus.QUEUED
        assert stored(sessions, first).attempts == 1
        wait_until(lambda: stored(sessions, first).attempts == 2)
    finally:
        worker.stop()


def test_a_defect_of_the_worker_itself_ends_it_and_is_reported_without_its_text(
    sessions: sessionmaker[Session],
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    capfd: pytest.CaptureFixture[str],
) -> None:
    """Such an error belongs to no job, and trying again could repeat it for ever."""
    defect = ValueError("PRIVATE TEXT")

    def fail(*_: object) -> None:
        raise defect

    monkeypatch.setattr(IndexJobRepository, "claim_next", fail)
    worker = IndexJobWorker(sessions, Processor(), idle_seconds=SHORT_WAIT)
    assert not worker.is_alive()
    worker.start()
    wait_until(lambda: not worker.is_alive())

    assert "The worker has stopped because of a defect: ValueError" in caplog.text
    assert "in fail" in caplog.text
    printed = capfd.readouterr()
    assert "PRIVATE TEXT" not in caplog.text + printed.out + printed.err


def test_a_log_that_cannot_be_written_does_not_print_the_error(
    migrated_database: IsolatedDatabase,
    sessions: sessionmaker[Session],
    monkeypatch: pytest.MonkeyPatch,
    capfd: pytest.CaptureFixture[str],
) -> None:
    """Python would print the failure of the log, and with it the error that was to be logged."""

    class FullDisk(io.StringIO):
        def write(self, _: str) -> int:
            raise OSError("no space left")

    monkeypatch.setattr(logging, "raiseExceptions", True)
    monkeypatch.setattr(worker_logger, "handlers", [logging.StreamHandler(FullDisk())])
    create_app(migrated_database.ai_settings())
    job = add_job(sessions)

    IndexJobWorker(sessions, Processor(fail_with(ValueError("PRIVATE TEXT")))).run_once()

    assert stored(sessions, job).status == JobStatus.FAILED
    assert "PRIVATE TEXT" not in capfd.readouterr().err


def test_the_worker_is_alive_until_it_is_stopped(sessions: sessionmaker[Session]) -> None:
    worker = IndexJobWorker(sessions, Processor(), idle_seconds=SHORT_WAIT)
    worker.start()
    assert worker.is_alive()

    worker.stop()
    assert not worker.is_alive()
