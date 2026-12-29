"""Shared by the tests of the worker and of its recovery."""

import time
from collections.abc import Callable
from datetime import UTC, datetime
from threading import Event
from uuid import UUID, uuid4

from sqlalchemy.orm import Session, sessionmaker

from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository

NOON = datetime(2026, 1, 1, 12, 0, tzinfo=UTC)
SHORT_WAIT = 0.01
TEST_LIMIT_SECONDS = 5


class Processor:
    """Remembers the jobs it was given and does with each what the test asks for."""

    def __init__(self, action: Callable[[IndexJob], None] = lambda job: None) -> None:
        self.jobs: list[IndexJob] = []
        self._action = action

    def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
        self.jobs.append(job)
        self._action(job)
        return job

    def finish(self, session: Session, job: IndexJob) -> None:
        pass


def fail_with(error: Exception) -> Callable[[IndexJob], None]:
    def action(_: IndexJob) -> None:
        raise error

    return action


def add_job(sessions: sessionmaker[Session], created_at: datetime = NOON, video_id: UUID | None = None) -> IndexJob:
    job = IndexJob.queued(uuid4(), video_id or uuid4(), f"videos/{uuid4()}.mp4", created_at)
    with sessions.begin() as session:
        IndexJobRepository(session).add_if_absent(job)
    return job


def stored(sessions: sessionmaker[Session], job: IndexJob) -> IndexJob:
    with sessions.begin() as session:
        return IndexJobRepository(session).find(job.id)


def wait_until(condition: Callable[[], bool]) -> None:
    deadline = time.monotonic() + TEST_LIMIT_SECONDS
    while not condition():
        assert time.monotonic() < deadline, "the expected state was not reached in time"
        time.sleep(SHORT_WAIT)
