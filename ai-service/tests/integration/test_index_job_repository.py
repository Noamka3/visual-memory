"""IndexJobRepository against a real PostgreSQL."""

from collections.abc import Iterator
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from uuid import uuid4

import pytest
from sqlalchemy import delete, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.db.engine import create_application_engine
from app.db.models import IndexJobRow
from app.jobs.index_job import IndexJob, JobStatus
from app.repositories.index_job_repository import IndexJobRepository
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.integration

NOON = datetime(2026, 1, 1, 12, 0, tzinfo=UTC)
LATER = NOON + timedelta(minutes=5)


@pytest.fixture
def sessions(migrated_database: IsolatedDatabase) -> Iterator[sessionmaker[Session]]:
    """Opens sessions whose changes are really saved; the jobs are removed after each test."""
    engine = create_application_engine(migrated_database.ai_settings())
    session_factory = sessionmaker(engine)
    yield session_factory
    with session_factory.begin() as session:
        session.execute(delete(IndexJobRow))
    engine.dispose()


def waiting_job(created_at: datetime = NOON) -> IndexJob:
    return IndexJob.queued(uuid4(), uuid4(), f"videos/{uuid4()}.mp4", created_at)


def save(sessions: sessionmaker[Session], *jobs: IndexJob) -> None:
    with sessions.begin() as session:
        for job in jobs:
            IndexJobRepository(session).add_if_absent(job)


def stored(sessions: sessionmaker[Session], job: IndexJob) -> IndexJob | None:
    with sessions.begin() as session:
        return IndexJobRepository(session).find(job.id)


def claim(sessions: sessionmaker[Session]) -> IndexJob | None:
    with sessions.begin() as session:
        return IndexJobRepository(session).claim_next(LATER)


def test_a_saved_job_is_read_back_exactly(sessions: sessionmaker[Session]) -> None:
    job = waiting_job()

    save(sessions, job)

    assert stored(sessions, job) == job


def test_an_unknown_job_is_not_found(sessions: sessionmaker[Session]) -> None:
    assert stored(sessions, waiting_job()) is None


def test_adding_a_job_again_leaves_the_first_one_as_it_was(sessions: sessionmaker[Session]) -> None:
    job = waiting_job()
    save(sessions, job)
    running = claim(sessions)

    save(sessions, job)

    assert stored(sessions, job) == running


def test_the_oldest_waiting_job_is_claimed_first(sessions: sessionmaker[Session]) -> None:
    newer = waiting_job(created_at=NOON + timedelta(seconds=1))
    older = waiting_job(created_at=NOON)
    save(sessions, newer, older)

    claimed = claim(sessions)

    assert claimed == older.start(LATER)
    assert stored(sessions, older) == claimed


def test_a_claimed_job_is_not_claimed_again(sessions: sessionmaker[Session]) -> None:
    save(sessions, waiting_job())

    assert claim(sessions) is not None
    assert claim(sessions) is None


def test_two_claims_at_the_same_moment_get_different_jobs(sessions: sessionmaker[Session]) -> None:
    first_job, second_job = waiting_job(NOON), waiting_job(NOON + timedelta(seconds=1))
    save(sessions, first_job, second_job)

    with sessions.begin() as one, sessions.begin() as other:
        first_claim = IndexJobRepository(one).claim_next(LATER)
        # The first claim is not committed yet: its job is locked, and the second claim skips it.
        second_claim = IndexJobRepository(other).claim_next(LATER)
        third_claim = IndexJobRepository(other).claim_next(LATER)

    assert first_claim.id == first_job.id
    assert second_claim.id == second_job.id
    assert third_claim is None


def test_the_result_of_a_running_job_is_saved(sessions: sessionmaker[Session]) -> None:
    save(sessions, waiting_job())
    failed = replace(claim(sessions), current_step="probe").fail("The video file is damaged.")

    with sessions.begin() as session:
        was_saved = IndexJobRepository(session).save_if_running(failed)

    assert was_saved
    assert stored(sessions, failed) == failed


def test_the_result_of_a_job_that_no_longer_runs_is_not_saved(sessions: sessionmaker[Session]) -> None:
    save(sessions, waiting_job())
    running = claim(sessions)
    with sessions.begin() as session:
        IndexJobRepository(session).save_if_running(running.succeed())

    with sessions.begin() as session:
        was_saved = IndexJobRepository(session).save_if_running(running.fail("too late"))

    assert not was_saved
    assert stored(sessions, running).status == JobStatus.SUCCEEDED


def test_changes_are_undone_when_the_transaction_fails(sessions: sessionmaker[Session]) -> None:
    job = waiting_job()

    with pytest.raises(RuntimeError), sessions.begin() as session:
        IndexJobRepository(session).add_if_absent(job)
        raise RuntimeError("something else in the same transaction failed")

    assert stored(sessions, job) is None


def test_a_query_that_takes_too_long_is_stopped(migrated_database: IsolatedDatabase) -> None:
    engine = create_application_engine(migrated_database.ai_settings(db_statement_timeout_ms=100))
    try:
        with engine.connect() as connection, pytest.raises(OperationalError) as failure:
            connection.execute(text("SELECT pg_sleep(5)"))
    finally:
        engine.dispose()

    assert failure.value.orig.sqlstate == "57014"  # query_canceled
