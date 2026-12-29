"""What the worker does after a crash or a database failure: no job is lost, stuck or done twice."""

from collections.abc import Callable, Iterator
from dataclasses import replace
from datetime import timedelta
from threading import Timer
from uuid import uuid4

import pytest
from sqlalchemy import Engine, text
from sqlalchemy.exc import OperationalError, ProgrammingError
from sqlalchemy.exc import TimeoutError as PoolTimeoutError
from sqlalchemy.orm import Session, sessionmaker

from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.jobs.index_job import INTERRUPTED_TOO_OFTEN, AttemptLimits, IndexJob, JobStatus
from app.jobs.worker import UNEXPECTED_FAILURE, IndexJobWorker
from app.repositories.index_job_repository import IndexJobRepository
from tests.integration.worker_helpers import (
    CLAIM,
    NOON,
    OUTCOME,
    RECOVERY,
    SHORT_WAIT,
    LostConnection,
    Processor,
    add_job,
    fail_with,
    stored,
    wait_until,
)

pytestmark = pytest.mark.integration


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


def test_an_end_is_kept_while_no_connection_is_free(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    processor = Processor()
    no_free_connection = LostConnection(sessions, OUTCOME, is_saved=False, error=PoolTimeoutError())

    run_cycles(IndexJobWorker(no_free_connection, processor))

    assert len(processor.jobs) == 1
    assert (stored(sessions, job).status, stored(sessions, job).attempts) == (JobStatus.SUCCEEDED, 1)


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


# --- What belongs to the success of a job fails ---------------------------------------------------


HALF_FINISHED = IndexJob.queued(uuid4(), uuid4(), f"videos/{uuid4()}.mp4", NOON)


def fail_to_finish(bad: IndexJob, error: Exception) -> Callable[[Session, IndexJob], None]:
    """Writes something first, which must not stay."""

    def finish(session: Session, job: IndexJob) -> None:
        if job.id == bad.id:
            IndexJobRepository(session).add_if_absent(HALF_FINISHED)
            raise error

    return finish


def test_a_defect_in_the_finish_fails_the_job_at_once_and_the_next_one_succeeds(
    sessions: sessionmaker[Session], caplog: pytest.LogCaptureFixture
) -> None:
    bad, good = add_job(sessions, NOON), add_job(sessions, NOON + timedelta(seconds=1))
    processor = Processor(finish=fail_to_finish(bad, ValueError("PRIVATE TEXT")))

    run_cycles(IndexJobWorker(sessions, processor))

    failed = stored(sessions, bad)
    assert (failed.status, failed.error_message, failed.attempts) == (JobStatus.FAILED, UNEXPECTED_FAILURE, 1)
    assert stored(sessions, HALF_FINISHED) is None
    assert stored(sessions, good).status == JobStatus.SUCCEEDED
    assert f"Job {bad.id} ended with an unexpected error: ValueError" in caplog.text
    assert "PRIVATE TEXT" not in caplog.text


def test_a_temporary_problem_in_the_finish_is_tried_again(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    problems = [TemporaryProcessingError("There is not enough free memory.")]

    def fail_once(_: Session, __: IndexJob) -> None:
        if problems:
            raise problems.pop()

    run_cycles(IndexJobWorker(sessions, Processor(finish=fail_once), retry_delay_seconds=0))

    assert (stored(sessions, job).status, stored(sessions, job).attempts) == (JobStatus.SUCCEEDED, 2)


def test_a_finish_that_always_fails_ends_the_job_after_three_attempts(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    processor = Processor(finish=fail_to_finish(job, TemporaryProcessingError("The disk is away.")))

    run_cycles(IndexJobWorker(sessions, processor, AttemptLimits(without_progress=3), retry_delay_seconds=0))

    failed = stored(sessions, job)
    assert (failed.status, failed.error_message, failed.attempts) == (JobStatus.FAILED, "The disk is away.", 3)


def test_a_job_that_waits_to_finish_again_lets_the_others_go_first(sessions: sessionmaker[Session]) -> None:
    bad, good = add_job(sessions, NOON), add_job(sessions, NOON + timedelta(seconds=1))
    processor = Processor(finish=fail_to_finish(bad, TemporaryProcessingError("The disk is away.")))

    run_cycles(IndexJobWorker(sessions, processor, retry_delay_seconds=30))

    assert (stored(sessions, bad).status, stored(sessions, bad).attempts) == (JobStatus.QUEUED, 1)
    assert stored(sessions, good).status == JobStatus.SUCCEEDED


def test_a_job_that_was_claimed_when_the_memory_was_full_is_processed(sessions: sessionmaker[Session]) -> None:
    job = add_job(sessions)
    full_memory = LostConnection(sessions, CLAIM, is_saved=True, error=MemoryError())

    run_cycles(IndexJobWorker(full_memory, Processor()))

    assert full_memory.was_lost
    assert (stored(sessions, job).status, stored(sessions, job).attempts) == (JobStatus.SUCCEEDED, 2)


@pytest.mark.parametrize(
    "error",
    [None, TemporaryProcessingError("The disk is away.")],
    ids=["when the finish is complete", "when the finish is undone"],
)
def test_a_connection_that_is_lost_at_the_end_of_the_finish_is_a_temporary_problem(
    sessions: sessionmaker[Session], error: Exception | None
) -> None:
    """The finish itself did not see it: only the savepoint around it does."""
    job = add_job(sessions)
    losses = []

    def lose_the_connection_once(session: Session, _: IndexJob) -> None:
        if losses:
            return
        losses.append(session.scalar(text("SELECT pg_backend_pid()")))
        with sessions.begin() as other_session:
            other_session.execute(text("SELECT pg_terminate_backend(:pid, 5000)"), {"pid": losses[0]})
        if error is not None:
            raise error

    run_cycles(IndexJobWorker(sessions, Processor(finish=lose_the_connection_once), retry_delay_seconds=0))

    assert (stored(sessions, job).status, stored(sessions, job).attempts) == (JobStatus.SUCCEEDED, 2)


def test_a_broken_rule_of_the_database_in_the_finish_is_a_defect(
    sessions: sessionmaker[Session], caplog: pytest.LogCaptureFixture
) -> None:
    """The same row would be refused again."""
    job = add_job(sessions)
    words = "PRIVATE TEXT"

    def break_a_rule(session: Session, _: IndexJob) -> None:
        IndexJobRepository(session).add_if_absent(replace(HALF_FINISHED, storage_key=words))

    run_cycles(IndexJobWorker(sessions, Processor(finish=break_a_rule)))

    failed = stored(sessions, job)
    assert (failed.status, failed.error_message, failed.attempts) == (JobStatus.FAILED, UNEXPECTED_FAILURE, 1)
    assert f"Job {job.id} ended with an unexpected error: IntegrityError" in caplog.text
    assert words not in caplog.text


@pytest.mark.parametrize(
    "error",
    [MemoryError(), ProgrammingError("UPDATE", {}, Exception("made up"))],
    ids=["full memory", "defect in the query"],
)
def test_an_end_that_can_never_be_saved_does_not_block_the_queue(
    sessions: sessionmaker[Session], monkeypatch: pytest.MonkeyPatch, error: Exception
) -> None:
    bad, good = add_job(sessions, NOON), add_job(sessions, NOON + timedelta(seconds=1))
    original = IndexJobRepository.save_if_running

    def refuse_the_success(repository: IndexJobRepository, saved: IndexJob) -> bool:
        if saved.id == bad.id and saved.status == JobStatus.SUCCEEDED:
            raise error
        return original(repository, saved)

    monkeypatch.setattr(IndexJobRepository, "save_if_running", refuse_the_success)
    run_cycles(IndexJobWorker(sessions, Processor()), count=10)

    failed = stored(sessions, bad)
    assert (failed.status, failed.error_message, failed.attempts) == (JobStatus.FAILED, INTERRUPTED_TOO_OFTEN, 3)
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
