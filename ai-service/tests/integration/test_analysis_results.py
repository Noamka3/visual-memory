"""The rules of AnalysisResults, for PostgreSQL and for the test double, so that both really behave alike.

Rules that need a database, such as transactions and jobs that no longer run, follow at the end.
"""

from collections.abc import Callable
from dataclasses import replace
from datetime import UTC, datetime
from uuid import uuid4

import pytest
from sqlalchemy import update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import AnalysisRunRow, IndexJobRow
from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, AnalysisOutcome, Provenance, SavedRun
from app.jobs.errors import JobNotRunningError
from app.jobs.index_job import IndexJob
from app.ml.contracts import PictureText, PictureVector, SpokenPart, TextLine
from app.repositories.analysis_repository import AnalysisRepository
from app.repositories.index_job_repository import IndexJobRepository
from tests.fakes.models import simulated
from tests.fakes.results import InMemoryAnalysisResults
from tests.integration.stored_results import StoredResults
from tests.integration.worker_helpers import add_job, stored

pytestmark = pytest.mark.integration

SPEECH, TEXT, VECTORS = AnalysisKind.SPEECH, AnalysisKind.ON_SCREEN_TEXT, AnalysisKind.VISUAL_VECTORS
MADE_BY = Provenance(simulated("model"), method="batch=1", source="video=a", video_sha256="a" * 64)
Results = InMemoryAnalysisResults | StoredResults


@pytest.fixture(params=["in memory", "PostgreSQL"])
def results(request: pytest.FixtureRequest, sessions: sessionmaker[Session]) -> Results:
    return InMemoryAnalysisResults() if request.param == "in memory" else StoredResults(sessions)


@pytest.fixture
def job(sessions: sessionmaker[Session]) -> IndexJob:
    return running_job(sessions)


def running_job(sessions: sessionmaker[Session]) -> IndexJob:
    add_job(sessions)
    with sessions.begin() as session:
        return IndexJobRepository(session).claim_next(datetime.now(UTC))


def begin(results: Results, job: IndexJob, provenance: Provenance = MADE_BY) -> SavedRun:
    return results.begin(job.id, job.video_id, SPEECH, provenance, batch_count=3)


def batch(number: int, text: str = "[simulated]", missing: tuple[int, ...] = ()) -> AnalysedBatch:
    parts = tuple(SpokenPart(number * 1000 + place, number * 1000 + place + 1, text) for place in range(2))
    return AnalysedBatch(number, number * 1000, number * 1000 + 1000, MADE_BY, parts, missing)


def test_a_run_goes_on_after_the_last_saved_batch(results: Results, job: IndexJob) -> None:
    run = begin(results, job)
    assert (run.batches_done, run.missing_seconds) == (0, ())
    results.save_batch(job.id, run.id, batch(0, missing=(3,)))
    results.save_batch(job.id, run.id, batch(1, missing=(7, 8)))

    assert begin(results, job) == SavedRun(run.id, batches_done=2, missing_seconds=(3, 7, 8))


def test_the_first_answer_of_a_batch_stays(results: Results, job: IndexJob) -> None:
    """A model can answer differently the second time. The two answers must not be mixed."""
    run = begin(results, job)
    results.save_batch(job.id, run.id, batch(0, "first", missing=(1,)))
    results.save_batch(job.id, run.id, batch(0, "second", missing=(2,)))

    assert [part.text for part in results.evidence(job.id, SPEECH)] == ["first", "first"]
    assert begin(results, job) == SavedRun(run.id, 1, (1,))


def test_no_batch_can_be_left_out(results: Results, job: IndexJob) -> None:
    run = begin(results, job)
    with pytest.raises(ValueError, match="before this one"):
        results.save_batch(job.id, run.id, batch(1))
    results.save_batch(job.id, run.id, batch(0))
    with pytest.raises(ValueError, match="missing"):
        results.complete(job.id, run.id)
    assert results.outcome(job.id, SPEECH) is None

    results.save_batch(job.id, run.id, batch(1))
    results.save_batch(job.id, run.id, batch(2))
    results.complete(job.id, run.id)
    assert results.outcome(job.id, SPEECH) == AnalysisOutcome.COMPLETED


@pytest.mark.parametrize(
    "change",
    [
        lambda made_by: replace(made_by, model=replace(made_by.model, name="other")),
        lambda made_by: replace(made_by, model=replace(made_by.model, version="2")),
        lambda made_by: replace(made_by, model=replace(made_by.model, settings="language=he")),
        lambda made_by: replace(made_by, model=replace(made_by.model, is_simulated=False)),
        lambda made_by: replace(made_by, method="batch=2"),
        lambda made_by: replace(made_by, source="video=b"),
        lambda made_by: replace(made_by, video_sha256="b" * 64),
        lambda made_by: replace(made_by, sound_track=1),
    ],
)
def test_another_origin_is_another_run_and_the_first_one_stays(
    results: Results, job: IndexJob, change: Callable[[Provenance], Provenance]
) -> None:
    run = begin(results, job)
    results.save_batch(job.id, run.id, batch(0))

    other = begin(results, job, change(MADE_BY))

    assert (other.id != run.id, other.batches_done) == (True, 0)
    assert begin(results, job) == SavedRun(run.id, 1)


def test_another_video_is_another_run(results: Results, job: IndexJob, sessions: sessionmaker[Session]) -> None:
    assert begin(results, job).id != begin(results, running_job(sessions)).id


def test_another_number_of_batches_for_the_same_origin_is_refused(results: Results, job: IndexJob) -> None:
    begin(results, job)
    with pytest.raises(ValueError, match="number of batches"):
        results.begin(job.id, job.video_id, SPEECH, MADE_BY, batch_count=4)


def test_a_later_attempt_can_find_that_there_is_nothing_to_do(results: Results, job: IndexJob) -> None:
    begin(results, job)
    results.skip(job.id, job.video_id, SPEECH, AnalysisOutcome.NOT_AVAILABLE)

    assert results.outcome(job.id, SPEECH) == AnalysisOutcome.NOT_AVAILABLE
    assert results.evidence(job.id, SPEECH) == []


# --- PostgreSQL only -------------------------------------------------------------------------------


@pytest.fixture
def database_results(sessions: sessionmaker[Session]) -> StoredResults:
    return StoredResults(sessions)


def test_every_kind_of_result_comes_back_as_it_was(database_results: StoredResults, job: IndexJob) -> None:
    texts = (PictureText(0, (TextLine('שלום "x"', 0.25), TextLine("b", None))), PictureText(5, ()))
    vectors = (PictureVector(0, (0.5, -1.0)), PictureVector(5, (0.0, 3.0)))
    for kind, evidence, dimensions in ((TEXT, texts, None), (VECTORS, vectors, 2)):
        made_by = replace(MADE_BY, dimensions=dimensions)
        run = database_results.begin(job.id, job.video_id, kind, made_by, batch_count=1)
        database_results.save_batch(job.id, run.id, AnalysedBatch(0, 0, 6, made_by, evidence))
        assert database_results.evidence(job.id, kind) == list(evidence)


def test_a_batch_without_results_counts_too(database_results: StoredResults, job: IndexJob) -> None:
    run = begin(database_results, job)
    database_results.save_batch(job.id, run.id, AnalysedBatch(0, 0, 1000, MADE_BY, ()))

    assert begin(database_results, job).batches_done == 1


def set_attempts(sessions: sessionmaker[Session], job: IndexJob) -> None:
    with sessions.begin() as session:
        attempts = {"attempts": 5, "attempts_without_progress": 2}
        session.execute(update(IndexJobRow).where(IndexJobRow.id == job.id).values(attempts))


def attempts_of(sessions: sessionmaker[Session], job: IndexJob) -> tuple[int, int]:
    saved = stored(sessions, job)
    return saved.attempts, saved.attempts_without_progress


def test_only_a_new_batch_counts_as_progress(
    sessions: sessionmaker[Session], database_results: StoredResults, job: IndexJob
) -> None:
    run = begin(database_results, job)
    set_attempts(sessions, job)
    database_results.save_batch(job.id, run.id, batch(0))
    assert attempts_of(sessions, job) == (5, 0), "the attempts in all are never forgotten"

    set_attempts(sessions, job)
    database_results.save_batch(job.id, run.id, batch(0))
    begin(database_results, job)
    begin(database_results, job, replace(MADE_BY, method="batch=9"))
    database_results.skip(job.id, job.video_id, TEXT, AnalysisOutcome.NOT_AVAILABLE)
    assert attempts_of(sessions, job) == (5, 2)


def test_a_batch_the_database_refuses_leaves_no_trace(
    sessions: sessionmaker[Session], database_results: StoredResults, job: IndexJob
) -> None:
    run = begin(database_results, job)
    set_attempts(sessions, job)
    refused = AnalysedBatch(0, 0, 1000, MADE_BY, (SpokenPart(0, 1, "good"), SpokenPart(5, 5, "no length")))

    with pytest.raises(IntegrityError):
        database_results.save_batch(job.id, run.id, refused)

    assert begin(database_results, job).batches_done == 0
    assert database_results.evidence(job.id, SPEECH) == []
    assert attempts_of(sessions, job) == (5, 2)


def test_a_job_cannot_use_the_analysis_of_another_video(database_results: StoredResults, job: IndexJob) -> None:
    with pytest.raises(IntegrityError, match="job_analyses_job_id_fkey"):
        database_results.begin(job.id, uuid4(), SPEECH, MADE_BY, batch_count=1)


def test_vectors_of_another_size_are_refused_by_the_database(database_results: StoredResults, job: IndexJob) -> None:
    made_by = replace(MADE_BY, dimensions=2)
    run = database_results.begin(job.id, job.video_id, VECTORS, made_by, batch_count=1)
    mixed = (PictureVector(0, (1.0, 1.0)), PictureVector(1, (1.0, 1.0, 1.0)))

    with pytest.raises(IntegrityError):
        database_results.save_batch(job.id, run.id, AnalysedBatch(0, 0, 2, made_by, mixed))


def test_nothing_is_saved_for_a_job_that_no_longer_runs(
    sessions: sessionmaker[Session], database_results: StoredResults, job: IndexJob
) -> None:
    run = begin(database_results, job)
    with sessions.begin() as session:
        IndexJobRepository(session).save_if_running(stored(sessions, job).fail("made up"))

    actions = [
        lambda: begin(database_results, job, replace(MADE_BY, source="new")),
        lambda: database_results.save_batch(job.id, run.id, batch(0)),
        lambda: database_results.complete(job.id, run.id),
        lambda: database_results.skip(job.id, job.video_id, SPEECH, AnalysisOutcome.NOT_AVAILABLE),
    ]
    for action in actions:
        with pytest.raises(JobNotRunningError):
            action()

    [only_run] = database_results.runs_of_video(job.video_id, SPEECH)
    assert only_run.batches_done == 0


def test_the_step_of_the_job_is_saved_without_touching_anything_else(
    sessions: sessionmaker[Session], database_results: StoredResults, job: IndexJob
) -> None:
    set_attempts(sessions, job)
    before = stored(sessions, job)

    begin(database_results, job)

    assert stored(sessions, job) == replace(before, current_step=SPEECH)


def test_two_sessions_that_ask_for_the_same_run_get_the_same_one(
    sessions: sessionmaker[Session], job: IndexJob
) -> None:
    with sessions.begin() as first:
        run_id = AnalysisRepository(first).find_or_add_run(job.video_id, SPEECH, MADE_BY, 3).id
    with sessions.begin() as second:
        assert AnalysisRepository(second).find_or_add_run(job.video_id, SPEECH, MADE_BY, 3).id == run_id
        assert second.query(AnalysisRunRow).filter_by(video_id=job.video_id).count() == 1
