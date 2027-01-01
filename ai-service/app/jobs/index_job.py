"""A request to process one video, and the rules of its life (docs/ARCHITECTURE.md, Section 5.5).

Nothing here knows about the database or HTTP, so the rules can be read and tested on their own.
"""

from dataclasses import dataclass, replace
from datetime import datetime
from enum import StrEnum
from typing import Self
from uuid import UUID

# The same limit as the database's index_jobs_error_message_check.
MAX_ERROR_LENGTH = 2000

# The name of the first step, which a job has from its start on.
FIRST_STEP = "probe"

INTERRUPTED_TOO_OFTEN = "The processing was interrupted too many times."


class JobStatus(StrEnum):
    QUEUED = "QUEUED"
    RUNNING = "RUNNING"
    SUCCEEDED = "SUCCEEDED"
    FAILED = "FAILED"


# From each status, the statuses a job may move to. SUCCEEDED and FAILED are final.
ALLOWED_TRANSITIONS = {
    JobStatus.QUEUED: {JobStatus.RUNNING},
    JobStatus.RUNNING: {JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.QUEUED},
    JobStatus.SUCCEEDED: set(),
    JobStatus.FAILED: set(),
}


class InvalidJobTransitionError(Exception):
    def __init__(self, current: JobStatus, target: JobStatus) -> None:
        super().__init__(f"A job cannot move from {current} to {target}")


@dataclass(frozen=True)
class AttemptLimits:
    # In a row, without a single new batch of results in between.
    without_progress: int = 3
    # Of the whole job. Ends a job that would otherwise make useless progress for ever, because of a mistake.
    total: int = 30


DEFAULT_ATTEMPT_LIMITS = AttemptLimits()


@dataclass(frozen=True)
class IndexJob:
    """One processing job. It never changes: every action returns a new job."""

    id: UUID
    video_id: UUID
    storage_key: str
    status: JobStatus
    created_at: datetime
    attempts: int = 0
    current_step: str | None = None
    started_at: datetime | None = None
    error_message: str | None = None
    duration_ms: int | None = None
    retry_at: datetime | None = None
    # How the visual evidence is made, and up to which time of the video it is saved.
    evidence_settings: str | None = None
    evidence_until_ms: int | None = None
    # Seconds of the video in which nothing could be seen. That something is not found there proves nothing.
    evidence_missing_seconds: tuple[int, ...] = ()
    # Set to 0 in the transaction that saves a new batch of results, and nowhere else.
    attempts_without_progress: int = 0
    # Of the whole file, once it has been read to its end.
    video_sha256: str | None = None

    @classmethod
    def queued(cls, job_id: UUID, video_id: UUID, storage_key: str, now: datetime) -> Self:
        """A new job, waiting for the worker."""
        return cls(job_id, video_id, storage_key, JobStatus.QUEUED, created_at=now)

    def start(self, now: datetime) -> Self:
        """The worker took the job. Every start counts as an attempt."""
        return self._move_to(
            JobStatus.RUNNING,
            attempts=self.attempts + 1,
            attempts_without_progress=self.attempts_without_progress + 1,
            started_at=now,
            current_step=FIRST_STEP,
            retry_at=None,
        )

    def succeed(self) -> Self:
        return self._move_to(JobStatus.SUCCEEDED, current_step=None)

    def fail(self, reason: str) -> Self:
        """Keeps current_step, which tells where the job failed."""
        return self._move_to(JobStatus.FAILED, error_message=reason[:MAX_ERROR_LENGTH])

    def requeue(self, retry_at: datetime | None = None) -> Self:
        """Back to waiting, if given until retry_at. The attempts stay, so they can be limited."""
        return self._move_to(JobStatus.QUEUED, current_step=None, started_at=None, retry_at=retry_at)

    def give_back(self, retry_at: datetime | None = None) -> Self:
        """The attempt ended for a reason that has nothing to do with the video, so it does not count."""
        return replace(
            self.requeue(retry_at),
            attempts=self.attempts - 1,
            # It is 0 already if this attempt made progress.
            attempts_without_progress=max(0, self.attempts_without_progress - 1),
        )

    def retry_or_fail(self, limits: AttemptLimits, reason: str, retry_at: datetime | None = None) -> Self:
        """After a problem that may pass: another attempt, if one is left."""
        is_stuck = self.attempts_without_progress >= limits.without_progress
        if is_stuck or self.attempts >= limits.total:
            return self.fail(reason)
        return self.requeue(retry_at)

    def _move_to(self, target: JobStatus, **changes: object) -> Self:
        """The only place where a status changes, so no action can skip the rules."""
        if target not in ALLOWED_TRANSITIONS[self.status]:
            raise InvalidJobTransitionError(self.status, target)
        return replace(self, status=target, **changes)
