"""Telling the backend how far a job is, and what it has found (docs/ARCHITECTURE.md, Section 11.2)."""

from dataclasses import dataclass
from uuid import UUID

from sqlalchemy.orm import Session, sessionmaker

from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.thumbnail_repository import ThumbnailRepository


class UnknownJobError(Exception):
    """There is no job with this id."""


@dataclass(frozen=True)
class JobState:
    job: IndexJob
    has_thumbnail: bool


class IndexJobReader:
    """Changes nothing."""

    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self._sessions = sessions

    def read_state(self, job_id: UUID) -> JobState:
        with self._sessions.begin() as session:
            job = IndexJobRepository(session).find(job_id)
            if job is None:
                raise UnknownJobError
            return JobState(job, ThumbnailRepository(session).exists(job_id))

    def read_thumbnail(self, job_id: UUID) -> bytes | None:
        """None if the job has no picture: not yet, not any more, or never."""
        with self._sessions.begin() as session:
            jpeg = ThumbnailRepository(session).find(job_id)
            if jpeg is None and IndexJobRepository(session).find(job_id) is None:
                raise UnknownJobError
            return jpeg
