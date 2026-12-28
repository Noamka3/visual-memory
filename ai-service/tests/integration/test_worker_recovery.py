"""What the worker does after a crash or a database failure: no job is lost, stuck or done twice."""

from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import replace
from datetime import timedelta
from threading import Timer

import pytest
from sqlalchemy import Engine, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.jobs.index_job import INTERRUPTED_TOO_OFTEN, AttemptLimits, IndexJob, JobStatus
from app.jobs.worker import IndexJobWorker
from app.repositories.index_job_repository import IndexJobRepository
from tests.integration.worker_helpers import (
    NOON,
    SHORT_WAIT,
    Processor,
    add_job,
    fail_with,
    stored,
    wait_until,
)

pytestmark = pytest.mark.integration

# The transactions of a new worker, in their order.
RECOVERY, CLAIM, OUTCOME = 1, 2, 3


class LostConnection:
    """Opens real sessions, but the connection breaks around the commit of one chosen transaction.

    The worker gets the same error in both cases and cannot know whether its change was saved.
    """

    def __init__(self, sessions: sessionmaker[Session], transaction: int, *, is_saved: bool) -> None:
        self._sessions = sessions
        self._broken_transaction = transaction
        self._is_saved = is_saved
        self._transactions = 0
        self.was_lost = False

    @contextmanager
    def begin(self) -> Iterator[Session]:
        self._transactions += 1
        is_broken = self._transactions == self._broken_transaction
        self.was_lost = self.was_lost or is_broken
        connection_lost = OperationalError("COMMIT", {}, Exception("connection lost"))
        with self._sessions.begin() as session:
            yield session
            if is_broken and not self._is_saved:
                raise connection_lost
        if is_broken:
            raise connection_lost


def interrupted_job(sessions: sessionmaker[Session], attempts: int = 1) -> IndexJob:
    """A job that is still marked as running although its process is gone."""
    job = add_job(sessions)
    for attempt in range(1, attempts + 1):
        with sessions.begin() as session:
            repository = IndexJobRepository(session)
            running = repository.claim_next(NOON)
            if attempt < attempts:
                repository.save_if_running(running.requeue())
    return stored(sessions, job)


def run_cycles(worker: IndexJobWorker, count: int = 6) -> None:
    for _ in range(count):
        worker.run_once()


# --- Restart ---------------------------------------------------------------------------------------


def test_after_a_restart_an_interrupted_job_is_processed_again(sessions: sessionmaker[Session]) -> None:
    job = interrupted_job(sessions)
    processor = Processor()

    IndexJobWorker(sessions, processor).run_once()

    assert [processed.id for processed in processor.jobs] == [job.id]
    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert stored(sessions, job).attempts == 2


def test_interrupted_jobs_are_recovered_before_the_first_job_starts(sessions: sessionmaker[Session]) -> None:
    interrupted = interrupted_job(sessions)
    older_waiting_job = add_job(sessions, NOON - timedelta(hours=1))
    seen_at_the_start = []

    def look_at_the_interrupted_job(job: IndexJob) -> None:
        if job.id == older_waiting_job.id:
            seen_at_the_start.append(stored(sessions, interrupted).status)

    IndexJobWorker(sessions, Processor(look_at_the_interrupted_job)).run_once()

    assert seen_at_the_start == [JobStatus.QUEUED]


def test_a_job_interrupted_too_often_fails_and_is_not_processed(sessions: sessionmaker[Session]) -> None:
    job = interrupted_job(sessions, attempts=3)
    processor = Processor()

    run_cycles(IndexJobWorker(sessions, processor, attempt_limits=AttemptLimits(without_progress=3)))

    assert processor.jobs == []
    assert stored(sessions, job).status == JobStatus.FAILED
    assert stored(sessions, job).error_message == INTERRUPTED_TOO_OFTEN


def test_recovery_changes_neither_finished_nor_waiting_jobs(sessions: sessionmaker[Session]) -> None:
    succeeded, failed = add_job(sessions), add_job(sessions, NOON + timedelta(seconds=1))
    IndexJobWorker(sessions, Processor()).run_once()
    IndexJobWorker(sessions, Processor(fail_with(ProcessingError("Damaged.")))).run_once()
    waiting = add_job(sessions, NOON + timedelta(seconds=2))
    before = [stored(sessions, job) for job in (succeeded, failed, waiting)]

    IndexJobWorker(sessions, Processor()).recover_interrupted_jobs()

    assert [job.status for job in before] == [JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.QUEUED]
    assert [stored(sessions, job) for job in before] == before


# --- Attempts --------------------------------------------------------------------------------------


def test_a_permanent_failure_is_not_tried_again(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    processor = Processor(fail_with(ProcessingError("The video file is damaged.")))

    run_cycles(IndexJobWorker(sessions, processor))
    run_cycles(IndexJobWorker(sessions, processor))  # and not after a restart either

    assert len(processor.jobs) == 1
    assert stored(sessions, job).attempts == 1


def test_failed_connections_and_recoveries_are_not_attempts(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    for _ in range(5):
        IndexJobWorker(LostConnection(sessions, RECOVERY, is_saved=False), Processor()).run_once()
        IndexJobWorker(sessions, Processor()).recover_interrupted_jobs()

    assert stored(sessions, job).attempts == 0


# --- Uncertain outcomes ----------------------------------------------------------------------------


@pytest.mark.parametrize("is_saved", [True, False], ids=["saved", "not saved"])
@pytest.mark.parametrize(
    ("action", "expected_status"),
    [
        pytest.param(lambda job: None, JobStatus.SUCCEEDED, id="success"),
        pytest.param(fail_with(ProcessingError("Damaged.")), JobStatus.FAILED, id="failure"),
    ],
)
def test_an_uncertain_outcome_is_settled_without_processing_again(
    sessions: sessionmaker[Session],
    action: Callable[[IndexJob], None],
    expected_status: JobStatus,
    is_saved: bool,
) -> None:
    job = add_job(sessions)
    processor = Processor(action)

    lost_connection = LostConnection(sessions, OUTCOME, is_saved=is_saved)
    run_cycles(IndexJobWorker(lost_connection, processor))
    assert lost_connection.was_lost

    assert len(processor.jobs) == 1
    assert stored(sessions, job).status == expected_status
    assert stored(sessions, job).attempts == 1


@pytest.mark.parametrize(
    ("is_saved", "attempts"),
    [
        pytest.param(True, 2, id="the claim was saved, so it counts"),
        pytest.param(False, 1, id="the claim was not saved"),
    ],
)
def test_after_an_uncertain_claim_the_job_is_processed_once(
    sessions: sessionmaker[Session], is_saved: bool, attempts: int
) -> None:
    job = add_job(sessions)
    processor = Processor()

    run_cycles(IndexJobWorker(LostConnection(sessions, CLAIM, is_saved=is_saved), processor))

    assert len(processor.jobs) == 1
    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert stored(sessions, job).attempts == attempts


@pytest.mark.parametrize("is_saved", [True, False], ids=["saved", "not saved"])
@pytest.mark.parametrize(
    ("error", "expected_status"),
    [
        (ProcessingError("Damaged."), JobStatus.FAILED),
        (TemporaryProcessingError("The disk is away."), JobStatus.QUEUED),
        (ProcessingStoppedError(), JobStatus.QUEUED),
        (ValueError("a mistake in the code"), JobStatus.FAILED),
    ],
    ids=["failure", "temporary problem", "shutdown", "unexpected error"],
)
def test_what_was_found_before_an_early_end_survives_a_lost_connection(
    sessions: sessionmaker[Session], error: Exception, expected_status: JobStatus, is_saved: bool
) -> None:
    """The worker started with a job without a duration. That old state must not come back."""
    job = add_job(sessions)

    def save_progress_and_end_early(running: IndexJob) -> None:
        with sessions.begin() as session:
            IndexJobRepository(session).save_if_running(replace(running, duration_ms=2000, current_step="thumbnail"))
        raise error

    lost_connection = LostConnection(sessions, OUTCOME, is_saved=is_saved)
    worker = IndexJobWorker(lost_connection, Processor(save_progress_and_end_early))
    worker.run_once()
    worker._save_the_end()

    assert lost_connection.was_lost
    saved = stored(sessions, job)
    assert (saved.status, saved.duration_ms) == (expected_status, 2000)
    if expected_status == JobStatus.FAILED:
        assert saved.current_step == "thumbnail"


def test_an_outcome_the_database_refuses_does_not_block_the_queue(sessions: sessionmaker[Session]) -> None:
    """PostgreSQL cannot store a NUL character. Saving the same outcome again would fail forever."""
    bad, good = add_job(sessions, NOON), add_job(sessions, NOON + timedelta(seconds=1))

    def fail_the_bad_job(job: IndexJob) -> None:
        if job.id == bad.id:
            raise ProcessingError("text with \0 in it")

    processor = Processor(fail_the_bad_job)
    run_cycles(IndexJobWorker(sessions, processor, attempt_limits=AttemptLimits(without_progress=3)), count=10)

    assert [job.id for job in processor.jobs].count(bad.id) == 3
    assert stored(sessions, bad).error_message == INTERRUPTED_TOO_OFTEN
    assert stored(sessions, good).status == JobStatus.SUCCEEDED


# --- Shutdown --------------------------------------------------------------------------------------


@pytest.mark.parametrize("is_saved", [True, False], ids=["saved", "not saved"])
def test_an_attempt_is_given_back_only_once(sessions: sessionmaker[Session], is_saved: bool) -> None:
    """The worker saves again when it is not sure. The second time must not take away another attempt."""
    job = interrupted_job(sessions, attempts=2)
    with sessions.begin() as session:
        IndexJobRepository(session).save_if_running(job.requeue())
    worker = IndexJobWorker(
        LostConnection(sessions, OUTCOME, is_saved=is_saved), Processor(fail_with(ProcessingStoppedError()))
    )

    worker.run_once()
    for _ in range(3):
        worker._save_the_end()

    assert stored(sessions, job).status == JobStatus.QUEUED
    assert stored(sessions, job).attempts == 2, "two interrupted attempts, and the third was given back"


def test_a_shutdown_that_cannot_be_saved_counts_the_attempt(sessions: sessionmaker[Session]) -> None:
    """The process ends before the database is back. The next one cannot know that it was a shutdown."""
    job = add_job(sessions)
    lost = LostConnection(sessions, OUTCOME, is_saved=False)
    IndexJobWorker(lost, Processor(fail_with(ProcessingStoppedError()))).run_once()

    IndexJobWorker(sessions, Processor()).run_once()

    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert stored(sessions, job).attempts == 2


def test_a_job_that_ends_while_the_shutdown_begins_keeps_its_result(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    worker = IndexJobWorker(sessions, Processor(lambda _: worker._stop_requested.set()), idle_seconds=SHORT_WAIT)
    worker.start()
    wait_until(lambda: stored(sessions, job).status == JobStatus.SUCCEEDED)

    assert worker.stop()
    assert stored(sessions, job).attempts == 1


# --- A real outage ---------------------------------------------------------------------------------


@pytest.fixture
def database_access(admin_engine: Engine) -> Iterator[Callable[[bool], None]]:
    """Cuts the service off from PostgreSQL and lets it in again."""

    def allow(is_allowed: bool) -> None:
        with admin_engine.begin() as connection:
            connection.execute(text(f"ALTER ROLE ai_app {'LOGIN' if is_allowed else 'NOLOGIN'}"))
        if not is_allowed:
            with admin_engine.begin() as connection:
                connection.execute(
                    text("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = 'ai_app'")
                )

    yield allow
    allow(True)


def test_an_outage_during_processing_neither_repeats_nor_loses_the_job(
    sessions: sessionmaker[Session], database_access: Callable[[bool], None], caplog: pytest.LogCaptureFixture
) -> None:
    job = add_job(sessions)

    def lose_the_database(_: IndexJob) -> None:
        database_access(False)
        Timer(0.3, database_access, args=[True]).start()

    processor = Processor(lose_the_database)
    worker = IndexJobWorker(sessions, processor, idle_seconds=SHORT_WAIT)
    worker.start()
    try:
        wait_until(lambda: "The worker cannot use the database" in caplog.text)
        wait_until(lambda: status_if_reachable(sessions, job) == JobStatus.SUCCEEDED)
    finally:
        worker.stop()

    assert len(processor.jobs) == 1
    assert stored(sessions, job).attempts == 1


def status_if_reachable(sessions: sessionmaker[Session], job: IndexJob) -> JobStatus | None:
    """The status, or None while the database refuses the connection."""
    try:
        return stored(sessions, job).status
    except OperationalError:
        return None
