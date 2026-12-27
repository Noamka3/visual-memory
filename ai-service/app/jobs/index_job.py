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

    @classmethod
    def queued(cls, job_id: UUID, video_id: UUID, storage_key: str, now: datetime) -> Self:
        """A new job, waiting for the worker."""
        return cls(job_id, video_id, storage_key, JobStatus.QUEUED, created_at=now)

    def start(self, now: datetime) -> Self:
        """The worker took the job. Every start counts as an attempt."""
        return self._move_to(JobStatus.RUNNING, attempts=self.attempts + 1, started_at=now)

    def succeed(self) -> Self:
        return self._move_to(JobStatus.SUCCEEDED, current_step=None)

    def fail(self, reason: str) -> Self:
        """Keeps current_step, which tells where the job failed."""
        return self._move_to(JobStatus.FAILED, error_message=reason[:MAX_ERROR_LENGTH])

    def requeue(self) -> Self:
        """The service stopped in the middle of the job. The attempts stay, so they can be limited."""
        return self._move_to(JobStatus.QUEUED, current_step=None, started_at=None)

    def recover(self, max_attempts: int) -> Self:
        """What becomes of a job whose processing was interrupted: another attempt, if one is left."""
        if self.attempts >= max_attempts:
            return self.fail(INTERRUPTED_TOO_OFTEN)
        return self.requeue()

    def _move_to(self, target: JobStatus, **changes: object) -> Self:
        """The only place where a status changes, so no action can skip the rules."""
        if target not in ALLOWED_TRANSITIONS[self.status]:
            raise InvalidJobTransitionError(self.status, target)
        return replace(self, status=target, **changes)
