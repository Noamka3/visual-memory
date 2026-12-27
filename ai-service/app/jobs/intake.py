"""Accepting jobs from the backend (docs/ARCHITECTURE.md, Section 5.4)."""

from datetime import UTC, datetime
from uuid import UUID

from sqlalchemy.orm import Session, sessionmaker

from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository


class JobConflictError(Exception):
    """The job id is already used for another video or file."""


class IndexJobIntake:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self._sessions = sessions

    def accept(self, job_id: UUID, video_id: UUID, storage_key: str) -> IndexJob:
        """Stores the job, or finds it if it was sent before. When this returns, the job is committed."""
        new_job = IndexJob.queued(job_id, video_id, storage_key, datetime.now(UTC))
        with self._sessions.begin() as session:
            repository = IndexJobRepository(session)
            repository.add_if_absent(new_job)
            stored_job = repository.find(job_id)

        is_same_request = (stored_job.video_id, stored_job.storage_key) == (video_id, storage_key)
        if not is_same_request:
            raise JobConflictError
        return stored_job

    def find(self, job_id: UUID) -> IndexJob | None:
        with self._sessions.begin() as session:
            return IndexJobRepository(session).find(job_id)
