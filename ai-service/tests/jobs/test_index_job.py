from collections.abc import Callable
from dataclasses import FrozenInstanceError, replace
from datetime import UTC, datetime, timedelta
from uuid import uuid4

import pytest

from app.jobs.index_job import (
    INTERRUPTED_TOO_OFTEN,
    MAX_ERROR_LENGTH,
    AttemptLimits,
    IndexJob,
    InvalidJobTransitionError,
    JobStatus,
)

CREATED_AT = datetime(2026, 1, 1, 10, 0, tzinfo=UTC)
STARTED_AT = CREATED_AT + timedelta(minutes=5)


def queued_job() -> IndexJob:
    return IndexJob.queued(uuid4(), uuid4(), "videos/example.mp4", CREATED_AT)


def running_job() -> IndexJob:
    return queued_job().start(STARTED_AT)


def succeeded_job() -> IndexJob:
    return running_job().succeed()


def failed_job() -> IndexJob:
    return running_job().fail("The video file is damaged.")


def test_a_new_job_waits_and_was_never_tried() -> None:
    job = queued_job()

    assert job.status == JobStatus.QUEUED
    assert job.attempts == 0
    assert job.started_at is None
    assert job.created_at == CREATED_AT


def test_starting_a_job_counts_the_attempt_and_keeps_the_time() -> None:
    job = queued_job().start(STARTED_AT)

    assert job.status == JobStatus.RUNNING
    assert job.attempts == 1
    assert job.started_at == STARTED_AT


def test_a_running_job_can_succeed() -> None:
    assert running_job().succeed().status == JobStatus.SUCCEEDED


def test_a_failed_job_keeps_the_reason() -> None:
    job = running_job().fail("The video file is damaged.")

    assert job.status == JobStatus.FAILED
    assert job.error_message == "The video file is damaged."


def test_the_step_is_kept_after_a_failure_and_cleared_otherwise() -> None:
    job = replace(running_job(), current_step="ocr")

    assert job.fail("reason").current_step == "ocr"
    assert job.succeed().current_step is None
    assert job.requeue().current_step is None


def test_a_long_reason_is_cut_to_what_the_database_accepts() -> None:
    job = running_job().fail("x" * (MAX_ERROR_LENGTH + 1))

    assert job.error_message == "x" * MAX_ERROR_LENGTH


def test_an_interrupted_job_waits_again_and_its_attempts_are_remembered() -> None:
    job = running_job().requeue()

    assert job.status == JobStatus.QUEUED
    assert job.started_at is None
    assert job.attempts == 1
    assert job.start(STARTED_AT).attempts == 2


def test_a_job_is_tried_again_until_its_attempts_are_used_up() -> None:
    first_attempt = queued_job().start(STARTED_AT)
    second_attempt = first_attempt.requeue().start(STARTED_AT)

    after_the_first = first_attempt.retry_or_fail(AttemptLimits(without_progress=2), INTERRUPTED_TOO_OFTEN)
    after_the_second = second_attempt.retry_or_fail(AttemptLimits(without_progress=2), INTERRUPTED_TOO_OFTEN)

    assert after_the_first.status == JobStatus.QUEUED
    assert after_the_second.status == JobStatus.FAILED
    assert after_the_second.error_message == INTERRUPTED_TOO_OFTEN


def test_a_job_that_is_given_back_is_as_if_it_never_started() -> None:
    waiting = queued_job()

    assert waiting.start(STARTED_AT).give_back() == waiting
    later = STARTED_AT + timedelta(seconds=30)
    assert waiting.start(STARTED_AT).give_back(later) == replace(waiting, retry_at=later)


@pytest.mark.parametrize("job", [queued_job(), succeeded_job(), failed_job()], ids=lambda job: job.status)
def test_only_a_running_job_can_be_tried_again(job: IndexJob) -> None:
    for max_attempts in (1, 3):
        with pytest.raises(InvalidJobTransitionError):
            job.retry_or_fail(AttemptLimits(without_progress=max_attempts), "reason")


@pytest.mark.parametrize(
    ("job", "change"),
    [
        pytest.param(queued_job(), IndexJob.succeed, id="a waiting job cannot succeed"),
        pytest.param(queued_job(), lambda job: job.fail("reason"), id="a waiting job cannot fail"),
        pytest.param(queued_job(), IndexJob.requeue, id="a waiting job cannot return to the queue"),
        pytest.param(running_job(), lambda job: job.start(STARTED_AT), id="a running job cannot start again"),
        pytest.param(succeeded_job(), lambda job: job.start(STARTED_AT), id="a succeeded job cannot start"),
        pytest.param(succeeded_job(), lambda job: job.fail("reason"), id="a succeeded job cannot fail"),
        pytest.param(succeeded_job(), IndexJob.requeue, id="a succeeded job cannot return to the queue"),
        pytest.param(failed_job(), lambda job: job.start(STARTED_AT), id="a failed job cannot start"),
        pytest.param(failed_job(), IndexJob.succeed, id="a failed job cannot succeed"),
        pytest.param(failed_job(), IndexJob.requeue, id="a failed job cannot return to the queue"),
    ],
)
def test_a_forbidden_change_is_refused(job: IndexJob, change: Callable[[IndexJob], IndexJob]) -> None:
    with pytest.raises(InvalidJobTransitionError):
        change(job)


def test_the_error_names_both_statuses() -> None:
    with pytest.raises(InvalidJobTransitionError, match="from FAILED to RUNNING"):
        failed_job().start(STARTED_AT)


def test_a_change_returns_a_new_job_and_leaves_the_old_one_as_it_was() -> None:
    waiting = queued_job()

    waiting.start(STARTED_AT)

    assert waiting.status == JobStatus.QUEUED
    with pytest.raises(FrozenInstanceError):
        waiting.status = JobStatus.RUNNING


def interrupted_attempts(job: IndexJob, limits: AttemptLimits, makes_progress: bool) -> int:
    """How often the job is started until it fails."""
    attempts = 0
    while job.status == JobStatus.QUEUED:
        assert attempts < 100, "this would go on for ever"
        job = job.start(STARTED_AT)
        attempts += 1
        if makes_progress:
            job = replace(job, attempts_without_progress=0)
        job = job.retry_or_fail(limits, INTERRUPTED_TOO_OFTEN)
    return attempts


@pytest.mark.parametrize(("makes_progress", "attempts"), [(False, 3), (True, 30)])
def test_progress_allows_more_attempts_but_never_without_end(makes_progress: bool, attempts: int) -> None:
    assert interrupted_attempts(queued_job(), AttemptLimits(without_progress=3, total=30), makes_progress) == attempts


def test_the_failures_without_progress_have_to_follow_each_other() -> None:
    limits = AttemptLimits(without_progress=2, total=30)
    after_one = running_job().retry_or_fail(limits, "reason")
    with_progress = replace(after_one.start(STARTED_AT), attempts_without_progress=0).retry_or_fail(limits, "reason")
    after_another = with_progress.start(STARTED_AT).retry_or_fail(limits, "reason")
    assert after_another.status == JobStatus.QUEUED
    assert after_another.start(STARTED_AT).retry_or_fail(limits, "reason").status == JobStatus.FAILED


@pytest.mark.parametrize("without_progress", [1, 0])
def test_a_shutdown_counts_neither_attempt_whether_there_was_progress_or_not(without_progress: int) -> None:
    given_back = replace(running_job(), attempts_without_progress=without_progress).give_back()

    assert (given_back.attempts, given_back.attempts_without_progress) == (0, 0)
