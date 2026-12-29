"""Building search indexes and publishing them, with a real database and made-up results.

The results here say that they are real, because a simulated index is never published. They exist only in
the throwaway database of the tests. The whole way of a video is in test_analysis.py, and what happens when
a process is killed in test_crashes.py.
"""

import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, replace
from datetime import UTC, datetime
from threading import Barrier, Event
from uuid import UUID, uuid4

import pytest
from sqlalchemy import func, select, text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import (
    ActiveIndexRow,
    AnalysisRunRow,
    IndexAnalysisRow,
    IndexJobRow,
    JobIndexRow,
    SearchIndexRow,
    SegmentRow,
)
from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, AnalysisOutcome, Provenance
from app.indexing.database_analysis_results import DatabaseAnalysisResults
from app.indexing.index_step import INDEX_STEP, IndexStep
from app.indexing.search_index import IndexOutcome, PublishableIndex, SegmentSettings, decide_replacement
from app.jobs.errors import JobNotRunningError, ProcessingError
from app.jobs.index_job import IndexJob, JobStatus
from app.jobs.worker import IndexJobWorker
from app.ml.contracts import ModelIdentity, PictureText, PictureVector, SpokenPart, TextLine
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.search_index_repository import SearchIndexRepository
from app.repositories.visual_evidence_repository import VisualEvidence, VisualEvidenceRepository
from tests.integration.worker_helpers import NOON, add_job, stored

pytestmark = pytest.mark.integration

SPEECH, TEXT, VECTORS = AnalysisKind.SPEECH, AnalysisKind.ON_SCREEN_TEXT, AnalysisKind.VISUAL_VECTORS
SHA256 = "a" * 64
MODEL = ModelIdentity("made up", "1", "", is_simulated=False)
ORIGIN = Provenance(MODEL, method="batch=1", source="made up", video_sha256=SHA256)
SETTINGS = SegmentSettings(10_000, 2000)
DURATION_MS = 26_000

# A slide that stays from 0.5 to 20 s, and another one until the end.
PICTURES = [
    VisualEvidence(500, 20_000, 1, 1, 1, "0" * 64),
    VisualEvidence(20_000, DURATION_MS, 1, 1, 1, "1" * 64),
]
EVIDENCE = {
    SPEECH: (SpokenPart(1000, 2000, "hello"), SpokenPart(9000, 17_000, "world")),
    TEXT: (
        PictureText(500, (TextLine("Title", 0.9), TextLine("one", None))),
        PictureText(20_000, (TextLine("Title", 0.8), TextLine("two", 0.7))),
    ),
    VECTORS: (PictureVector(500, (1.0, 0.0)), PictureVector(20_000, (0.0, 1.0))),
}


@dataclass
class Library:
    """Jobs whose analyses are done, and what the database says about their indexes."""

    sessions: sessionmaker[Session]

    def analysed_job(
        self,
        video_id: UUID | None = None,
        kinds: tuple[AnalysisKind, ...] = (SPEECH, TEXT, VECTORS),
        origin: Provenance = ORIGIN,
        evidence: dict[AnalysisKind, tuple] = EVIDENCE,
    ) -> IndexJob:
        """A running job, as it is after the analysis step."""
        with self.sessions.begin() as session:
            jobs = IndexJobRepository(session)
            new_job = IndexJob.queued(uuid4(), video_id or uuid4(), f"videos/{uuid4()}.mp4", NOON)
            jobs.add_if_absent(new_job)
            session.execute(
                update(IndexJobRow)
                .where(IndexJobRow.id == new_job.id)
                .values(
                    status=JobStatus.RUNNING,
                    started_at=NOON,
                    attempts=1,
                    video_sha256=origin.video_sha256,
                    duration_ms=DURATION_MS,
                )
            )
            VisualEvidenceRepository(session).add(new_job.id, PICTURES)
        results = DatabaseAnalysisResults(self.sessions)
        for kind in AnalysisKind:
            if kind not in kinds:
                results.skip(new_job.id, new_job.video_id, kind, AnalysisOutcome.NOT_AVAILABLE)
                continue
            made_by = replace(origin, dimensions=2) if kind == VECTORS else origin
            run = results.begin(new_job.id, new_job.video_id, kind, made_by, batch_count=1)
            results.save_batch(new_job.id, run.id, AnalysedBatch(0, 0, DURATION_MS, made_by, evidence[kind]))
            results.complete(new_job.id, run.id)
        return stored(self.sessions, new_job)

    def step(self, settings: SegmentSettings = SETTINGS) -> IndexStep:
        return IndexStep(self.sessions, settings)

    def built_job(self, *arguments: object, settings: SegmentSettings = SETTINGS, **named: object) -> IndexJob:
        job = self.analysed_job(*arguments, **named)
        self.step(settings).build(job)
        return job

    def publish(self, job: IndexJob) -> IndexOutcome | None:
        """Ends the job, like the worker does."""
        with self.sessions.begin() as session:
            self.step().publish(session, job)
            assert IndexJobRepository(session).save_if_running(stored(self.sessions, job).succeed())
        return self.outcome(job)

    def outcome(self, job: IndexJob) -> str | None:
        with self.sessions() as session:
            return session.scalars(select(JobIndexRow.outcome).where(JobIndexRow.job_id == job.id)).one()

    def index_id(self, job: IndexJob) -> int | None:
        with self.sessions() as session:
            return session.scalars(select(JobIndexRow.index_id).where(JobIndexRow.job_id == job.id)).one()

    def active(self, video_id: UUID) -> tuple[int, UUID] | None:
        with self.sessions() as session:
            row = session.get(ActiveIndexRow, video_id)
            return None if row is None else (row.index_id, row.job_id)

    def segments(self, index_id: int) -> list[SegmentRow]:
        with self.sessions() as session:
            of_the_index = select(SegmentRow).where(SegmentRow.index_id == index_id)
            return list(session.scalars(of_the_index.order_by(SegmentRow.start_ms)))

    def count(self, table: type) -> int:
        with self.sessions() as session:
            return session.scalar(select(func.count()).select_from(table))


@pytest.fixture
def library(sessions: sessionmaker[Session]) -> Library:
    return Library(sessions)


# --- Building --------------------------------------------------------------------------------------


def test_the_segments_contain_the_evidence_of_their_time(library: Library) -> None:
    job = library.built_job()

    segments = library.segments(library.index_id(job))

    assert [(segment.start_ms, segment.end_ms) for segment in segments] == [
        (0, 10_000),
        (8000, 18_000),
        (16_000, 26_000),
    ]
    assert [segment.transcript for segment in segments] == ["hello world", "world", "world"]
    assert [segment.ocr_text for segment in segments] == ["Title\none", "Title\none", "Title\none\ntwo"]
    assert [list(segment.visual_embedding) for segment in segments] == [[1, 0], [1, 0], [0.5, 0.5]]
    assert segments[2].ocr_lines == [
        {"time_ms": 500, "text": "Title", "confidence": 0.9},
        {"time_ms": 500, "text": "one", "confidence": None},
        {"time_ms": 20_000, "text": "two", "confidence": 0.7},
    ]


def test_the_index_says_what_it_was_made_from(library: Library) -> None:
    job = library.analysed_job(kinds=(SPEECH,))
    with library.sessions.begin() as session:
        session.execute(update(IndexJobRow).values(evidence_missing_seconds=[7, 8]))
    library.step().build(job)

    with library.sessions() as session:
        index = session.scalars(select(SearchIndexRow)).one()
        analyses = session.scalars(select(IndexAnalysisRow).order_by(IndexAnalysisRow.kind)).all()
        run_id = session.scalars(select(AnalysisRunRow.id)).one()

    assert (index.video_id, index.video_sha256, index.job_id) == (job.video_id, SHA256, job.id)
    assert (index.segment_length_ms, index.segment_overlap_ms, index.method_version) == (10_000, 2000, 1)
    assert index.missing_picture_seconds == [7, 8]
    assert [(analysis.kind, analysis.outcome, analysis.run_id) for analysis in analyses] == [
        (TEXT, "NOT_AVAILABLE", None),
        (SPEECH, "COMPLETED", run_id),
        (VECTORS, "NOT_AVAILABLE", None),
    ]
    assert all(segment.visual_embedding is None and segment.ocr_text is None for segment in library.segments(index.id))
    # Asked in SQL, because Python cannot tell an empty column from the JSON value "null".
    with library.sessions() as session:
        empty = text("SELECT count(*) FROM segments WHERE ocr_lines IS NULL AND ocr_text IS NULL")
        assert session.scalar(empty) == 3


def test_vectors_that_cancel_each_other_give_no_vector(library: Library) -> None:
    """A vector of zeros has no direction, and a comparison with it is "not a number"."""
    opposite = {**EVIDENCE, VECTORS: (PictureVector(500, (1.0, 2.0)), PictureVector(20_000, (-1.0, -2.0)))}
    job = library.built_job(evidence=opposite)

    vectors = [segment.visual_embedding for segment in library.segments(library.index_id(job))]

    assert [None if vector is None else list(vector) for vector in vectors] == [[1, 2], [1, 2], None]


def test_the_same_index_is_built_only_once(library: Library) -> None:
    first = library.built_job()
    library.step().build(first)
    second = library.built_job(first.video_id)

    assert library.index_id(first) == library.index_id(second)
    assert (library.count(SearchIndexRow), library.count(SegmentRow)) == (1, 3)


def test_other_settings_give_another_index_and_the_first_one_stays(library: Library) -> None:
    first = library.built_job()
    before = library.index_id(first)
    second = library.built_job(first.video_id, settings=SegmentSettings(5000, 0))

    assert library.index_id(second) != before
    assert (len(library.segments(before)), len(library.segments(library.index_id(second)))) == (3, 6)


def test_without_any_results_there_is_no_index(library: Library) -> None:
    job = library.built_job(kinds=())

    assert library.publish(job) == IndexOutcome.NOTHING_ANALYSED
    assert (library.count(SearchIndexRow), library.active(job.video_id)) == (0, None)


def test_a_failure_while_building_leaves_nothing(library: Library, monkeypatch: pytest.MonkeyPatch) -> None:
    job = library.analysed_job()
    original = SearchIndexRepository.add_segments

    def fail_afterwards(*arguments: object) -> None:
        original(*arguments)
        raise ConnectionError("made up")

    with monkeypatch.context() as patch:
        patch.setattr(SearchIndexRepository, "add_segments", fail_afterwards)
        with pytest.raises(ConnectionError):
            library.step().build(job)
    assert [library.count(table) for table in (SearchIndexRow, IndexAnalysisRow, SegmentRow, JobIndexRow)] == [0] * 4

    library.step().build(job)
    assert library.count(SegmentRow) == 3


def test_an_index_that_mixes_simulated_and_real_results_is_refused(library: Library) -> None:
    job = library.analysed_job(kinds=(SPEECH, TEXT))
    simulated = replace(ORIGIN, model=replace(MODEL, is_simulated=True))
    results = DatabaseAnalysisResults(library.sessions)
    run = results.begin(job.id, job.video_id, SPEECH, simulated, batch_count=1)
    results.save_batch(job.id, run.id, AnalysedBatch(0, 0, 1, simulated, ()))
    results.complete(job.id, run.id)

    with pytest.raises(IntegrityError):
        library.step().build(job)
    assert library.count(SearchIndexRow) == 0


def test_an_unfinished_analysis_is_never_used(library: Library) -> None:
    job = library.analysed_job()
    DatabaseAnalysisResults(library.sessions).begin(
        job.id, job.video_id, SPEECH, replace(ORIGIN, method="another"), batch_count=1
    )

    with pytest.raises(ValueError, match="not finished"):
        library.step().build(job)


def test_nothing_is_built_for_a_job_that_no_longer_runs(library: Library) -> None:
    job = library.analysed_job()
    with library.sessions.begin() as session:
        IndexJobRepository(session).save_if_running(job.fail("made up"))

    with pytest.raises(JobNotRunningError):
        library.step().build(job)
    assert library.count(SearchIndexRow) == 0


def test_the_job_says_that_its_index_is_built(library: Library) -> None:
    job = library.built_job()

    assert stored(library.sessions, job) == replace(job, current_step=INDEX_STEP)


# --- Publishing ------------------------------------------------------------------------------------


def test_an_index_is_not_active_before_it_is_published(library: Library) -> None:
    job = library.built_job()
    assert (library.active(job.video_id), library.outcome(job)) == (None, None)

    assert library.publish(job) == IndexOutcome.PUBLISHED
    assert library.active(job.video_id) == (library.index_id(job), job.id)


def test_a_newer_job_replaces_the_index_and_the_older_index_stays(library: Library) -> None:
    old = library.built_job()
    library.publish(old)
    new = library.built_job(old.video_id, settings=SegmentSettings(5000, 0))
    assert library.active(old.video_id) == (library.index_id(old), old.id)

    assert library.publish(new) == IndexOutcome.PUBLISHED

    assert library.active(old.video_id) == (library.index_id(new), new.id)
    assert len(library.segments(library.index_id(old))) == 3


def test_an_older_job_that_ends_later_does_not_replace_the_index_of_a_newer_one(library: Library) -> None:
    old = library.built_job()
    new = library.built_job(old.video_id, settings=SegmentSettings(5000, 0))
    library.publish(new)

    assert library.publish(old) == IndexOutcome.NEWER_JOB_PUBLISHED
    assert library.active(old.video_id) == (library.index_id(new), new.id)
    assert stored(library.sessions, old).status == JobStatus.SUCCEEDED


def test_an_index_without_an_analysis_of_the_active_one_does_not_replace_it(library: Library) -> None:
    full = library.built_job()
    library.publish(full)
    poorer = library.built_job(full.video_id, kinds=(SPEECH,))

    assert library.publish(poorer) == IndexOutcome.WOULD_LOSE_ANALYSIS
    assert library.active(full.video_id) == (library.index_id(full), full.id)
    assert stored(library.sessions, poorer).status == JobStatus.SUCCEEDED


def test_a_newer_job_that_was_refused_does_not_stop_an_older_one(library: Library) -> None:
    first = library.built_job()
    library.publish(first)
    middle = library.built_job(first.video_id, settings=SegmentSettings(5000, 0))
    poorer = library.built_job(first.video_id, kinds=(SPEECH,))
    assert library.publish(poorer) == IndexOutcome.WOULD_LOSE_ANALYSIS

    assert library.publish(middle) == IndexOutcome.PUBLISHED


def test_a_newer_job_with_the_same_index_counts_as_the_one_that_published_it(library: Library) -> None:
    """Otherwise a job in between could still replace it."""
    first = library.built_job()
    library.publish(first)
    middle = library.built_job(first.video_id, settings=SegmentSettings(5000, 0))
    last = library.built_job(first.video_id)

    assert library.publish(last) == IndexOutcome.PUBLISHED
    assert library.active(first.video_id) == (library.index_id(first), last.id)
    assert library.publish(middle) == IndexOutcome.NEWER_JOB_PUBLISHED


def test_a_simulated_index_is_built_and_never_published(library: Library) -> None:
    job = library.built_job(origin=replace(ORIGIN, model=replace(MODEL, is_simulated=True)))

    assert library.publish(job) == IndexOutcome.SIMULATED
    assert library.active(job.video_id) is None


def test_other_videos_are_not_touched(library: Library) -> None:
    one, other = library.built_job(), library.built_job()
    library.publish(one)
    library.publish(other)

    assert library.active(one.video_id) == (library.index_id(one), one.id)
    assert library.active(other.video_id) == (library.index_id(other), other.id)


# --- Two jobs at the same time ---------------------------------------------------------------------


def wait_until_somebody_waits_for_a_lock(library: Library) -> None:
    waiting = text("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
    deadline = time.monotonic() + 5
    with library.sessions() as session:
        while session.scalar(waiting) == 0:
            session.rollback()
            assert time.monotonic() < deadline, "nobody waited, so the test would show nothing"
            time.sleep(0.01)


@pytest.mark.parametrize("has_active_index", [False, True], ids=["the first index", "an index is active"])
@pytest.mark.parametrize("newer_is_first", [False, True], ids=["older first", "newer first"])
def test_the_newest_job_wins_whoever_gets_the_lock_first(
    library: Library, has_active_index: bool, newer_is_first: bool
) -> None:
    """The second one has to wait for the first, and must then see what the first has done."""
    video_id = uuid4()
    if has_active_index:
        library.publish(library.built_job(video_id))
    older = library.built_job(video_id, settings=SegmentSettings(5000, 0))
    newer = library.built_job(video_id, settings=SegmentSettings(4000, 0))
    first, second = (newer, older) if newer_is_first else (older, newer)

    with ThreadPoolExecutor(1) as other_worker:
        with library.sessions.begin() as session:
            library.step().publish(session, first)
            answer = other_worker.submit(library.publish, second)
            wait_until_somebody_waits_for_a_lock(library)
        second_outcome = answer.result(timeout=10)

    assert library.active(video_id) == (library.index_id(newer), newer.id)
    assert library.outcome(first) == IndexOutcome.PUBLISHED
    expected = IndexOutcome.NEWER_JOB_PUBLISHED if newer_is_first else IndexOutcome.PUBLISHED
    assert second_outcome == expected


def test_nobody_can_publish_between_the_comparison_and_the_replacement(
    library: Library, monkeypatch: pytest.MonkeyPatch
) -> None:
    """The older job has compared itself with the active index, and only then the newer one comes."""
    first = library.built_job()
    library.publish(first)
    older = library.built_job(first.video_id, settings=SegmentSettings(5000, 0))
    newer = library.built_job(first.video_id, settings=SegmentSettings(4000, 0))
    answers = []

    with ThreadPoolExecutor(1) as other_worker:

        def decide_while_the_newer_job_comes(*indexes: PublishableIndex) -> IndexOutcome:
            if not answers:
                answers.append(other_worker.submit(library.publish, newer))
                wait_until_somebody_waits_for_a_lock(library)
            return decide_replacement(*indexes)

        monkeypatch.setattr("app.indexing.index_step.decide_replacement", decide_while_the_newer_job_comes)
        assert library.publish(older) == IndexOutcome.PUBLISHED
        assert answers[0].result(timeout=10) == IndexOutcome.PUBLISHED

    assert library.active(first.video_id) == (library.index_id(newer), newer.id)


def test_many_jobs_that_publish_at_once_leave_the_newest_one(library: Library) -> None:
    video_id = uuid4()
    jobs = [library.built_job(video_id, settings=SegmentSettings(length, 0)) for length in range(3000, 11_000, 1000)]
    together = Barrier(len(jobs))

    def publish(job: IndexJob) -> str:
        together.wait(timeout=10)
        return library.publish(job)

    with ThreadPoolExecutor(len(jobs)) as workers:
        outcomes = list(workers.map(publish, jobs))

    assert library.active(video_id) == (library.index_id(jobs[-1]), jobs[-1].id)
    assert outcomes[-1] == IndexOutcome.PUBLISHED
    assert set(outcomes) <= {IndexOutcome.PUBLISHED, IndexOutcome.NEWER_JOB_PUBLISHED}


# --- Together with the end of the job --------------------------------------------------------------


class BuildsAnIndex:
    """A processor whose analyses are done already."""

    def __init__(self, library: Library) -> None:
        self._library = library

    def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
        self._library.step().build(job)
        return job

    def finish(self, session: Session, job: IndexJob) -> None:
        self._library.step().publish(session, job)


def waiting_job(library: Library, video_id: UUID | None = None) -> IndexJob:
    """Its analyses are done, and the worker has to take it again."""
    job = library.analysed_job(video_id)
    with library.sessions.begin() as session:
        IndexJobRepository(session).save_if_running(job.requeue())
    return job


def test_the_index_is_published_in_the_transaction_that_ends_the_job(
    library: Library, monkeypatch: pytest.MonkeyPatch
) -> None:
    """If the end of the job cannot be saved, nothing is published either. The next try does both."""
    job = waiting_job(library)
    original = IndexJobRepository.save_if_running
    failures = []

    def fail_once(repository: IndexJobRepository, saved: IndexJob) -> bool:
        result = original(repository, saved)
        if saved.status == JobStatus.SUCCEEDED and not failures:
            failures.append(saved.id)
            repository._session.execute(text("SELECT pg_terminate_backend(pg_backend_pid())"))
        return result

    monkeypatch.setattr(IndexJobRepository, "save_if_running", fail_once)
    worker = IndexJobWorker(library.sessions, BuildsAnIndex(library), retry_delay_seconds=0)

    assert not worker.run_once()
    assert (stored(library.sessions, job).status, library.active(job.video_id)) == (JobStatus.RUNNING, None)

    worker.run_once()
    assert stored(library.sessions, job).status == JobStatus.SUCCEEDED
    assert library.active(job.video_id) == (library.index_id(job), job.id)
    assert stored(library.sessions, job).attempts == 2, "the video was not processed again"


def test_a_job_that_was_ended_meanwhile_publishes_nothing(library: Library) -> None:
    job = waiting_job(library)

    class EndsTheJob(BuildsAnIndex):
        def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
            processed = super().process(job, stop_requested)
            with library.sessions.begin() as session:
                IndexJobRepository(session).save_if_running(job.fail("made up"))
            return processed

    IndexJobWorker(library.sessions, EndsTheJob(library)).run_once()

    assert stored(library.sessions, job).status == JobStatus.FAILED
    assert library.active(job.video_id) is None


def test_a_job_that_fails_after_building_leaves_the_active_index_as_it_was(library: Library) -> None:
    good = library.built_job()
    library.publish(good)
    bad = waiting_job(library, good.video_id)

    class FailsAfterwards(BuildsAnIndex):
        def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
            super().process(job, stop_requested)
            raise ProcessingError("made up")

    IndexJobWorker(library.sessions, FailsAfterwards(library)).run_once()

    assert (stored(library.sessions, bad).status, library.outcome(bad)) == (JobStatus.FAILED, None)
    assert library.active(good.video_id) == (library.index_id(good), good.id)


def test_jobs_are_numbered_in_the_order_in_which_they_were_accepted(library: Library) -> None:
    later_clock = add_job(library.sessions, datetime(2030, 1, 1, tzinfo=UTC))
    earlier_clock = add_job(library.sessions, datetime(2020, 1, 1, tzinfo=UTC))

    with library.sessions() as session:
        in_order = session.scalars(select(IndexJobRow.id).order_by(IndexJobRow.accepted_order)).all()
    assert in_order == [later_clock.id, earlier_clock.id]
