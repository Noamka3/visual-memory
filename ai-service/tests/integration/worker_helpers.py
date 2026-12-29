"""Shared by the tests of the worker and of its recovery."""

import time
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from datetime import UTC, datetime
from threading import Event
from uuid import UUID, uuid4

from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository

NOON = datetime(2026, 1, 1, 12, 0, tzinfo=UTC)
SHORT_WAIT = 0.01
TEST_LIMIT_SECONDS = 5

# The transactions of a new worker, in their order.
RECOVERY, CLAIM, OUTCOME = 1, 2, 3


class Processor:
    """Remembers the jobs it was given and does with each what the test asks for."""

    def __init__(
        self,
        action: Callable[[IndexJob], None] = lambda job: None,
        finish: Callable[[Session, IndexJob], None] = lambda session, job: None,
    ) -> None:
        self.jobs: list[IndexJob] = []
        self._action = action
        self._finish = finish

    def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
        self.jobs.append(job)
        self._action(job)
        return job

    def finish(self, session: Session, job: IndexJob) -> None:
        self._finish(session, job)


class LostConnection:
    """Opens real sessions, but the connection breaks around the commit of one chosen transaction.

    The worker gets the same error in both cases and cannot know whether its change was saved. A test can
    choose another error than that of a lost connection.
    """

    def __init__(
        self, sessions: sessionmaker[Session], transaction: int, *, is_saved: bool, error: Exception | None = None
    ) -> None:
        self._sessions = sessions
        self._broken_transaction = transaction
        self._is_saved = is_saved
        self._error = error or OperationalError("COMMIT", {}, Exception("connection lost"))
        self._transactions = 0
        self.was_lost = False

    @contextmanager
    def begin(self) -> Iterator[Session]:
        self._transactions += 1
        is_broken = self._transactions == self._broken_transaction
        self.was_lost = self.was_lost or is_broken
        with self._sessions.begin() as session:
            yield session
            if is_broken and not self._is_saved:
                raise self._error
        if is_broken:
            raise self._error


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
