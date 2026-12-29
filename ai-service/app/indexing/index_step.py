"""Builds the search index of a job, and makes it the active one (docs/ARCHITECTURE.md, Section 6.5).

These are two separate transactions. An index is built completely or not at all, and until it is
published no search uses it. This is only the order of the work: the rules are in search_index.py and
segment_content.py, and the SQL is in SearchIndexRepository.
"""

import logging

from sqlalchemy.orm import Session, sessionmaker

from app.indexing.analysis_results import EVIDENCE_KINDS, TEXT_VECTOR_KINDS, AnalysisKind, AnalysisOutcome
from app.indexing.search_index import (
    IndexOutcome,
    PublishableIndex,
    SearchIndex,
    SegmentSettings,
    UsedAnalysis,
    decide_replacement,
)
from app.indexing.segment_content import SegmentContent
from app.indexing.segment_source import describe_index, read_segments
from app.jobs.errors import JobNotRunningError
from app.jobs.index_job import IndexJob
from app.repositories.analysis_repository import AnalysisRepository
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.search_index_repository import SearchIndexRepository, VectorRuns

logger = logging.getLogger(__name__)

INDEX_STEP = "search index"
ALL_KINDS = EVIDENCE_KINDS + TEXT_VECTOR_KINDS


class IndexStep:
    def __init__(self, sessions: sessionmaker[Session], settings: SegmentSettings) -> None:
        self._sessions = sessions
        self._settings = settings

    def build(self, job: IndexJob) -> None:
        """Call it when every analysis of the job has ended. Can be repeated: the same index is built once.

        If two jobs build the same index at the same moment, the database refuses the second one. It is
        tried again and finds the index.
        """
        self._show_the_step(job)
        with self._sessions.begin() as session:
            saved_job = _lock_running_job(session, job)
            index = describe_index(session, saved_job, self._settings, ALL_KINDS)
            indexes = SearchIndexRepository(session)
            if not index.has_analyses:
                indexes.set_job_index(job.id, job.video_id, None, IndexOutcome.NOTHING_ANALYSED)
                logger.info("Job %s: no search index, because nothing was analysed", job.id)
                return

            index_id = indexes.find(index)
            if index_id is None:
                index_id = indexes.add(index, job.id)
                self._add_segments(session, job, index, index_id)
            else:
                logger.info("Job %s: search index %s exists already", job.id, index_id)
            indexes.set_job_index(job.id, job.video_id, index_id, outcome=None)

    def publish(self, session: Session, job: IndexJob) -> None:
        """Belongs into the transaction that marks the job as succeeded, so both happen or neither."""
        indexes = SearchIndexRepository(session)
        index_id = indexes.find_index_of_job(job.id)
        if index_id is None:
            return
        new = indexes.find_publishable(index_id, job.id)
        outcome = _activate_if_allowed(indexes, job, new)
        indexes.set_job_index(job.id, job.video_id, index_id, outcome)
        logger.info("Job %s: search index %s: %s", job.id, index_id, outcome)

    def _show_the_step(self, job: IndexJob) -> None:
        with self._sessions.begin() as session:
            _lock_running_job(session, job)
            IndexJobRepository(session).set_current_step(job.id, INDEX_STEP)

    def _add_segments(self, session: Session, job: IndexJob, index: SearchIndex, index_id: int) -> None:
        contents = read_segments(session, index)
        for analysis in index.analyses:
            if analysis.kind in TEXT_VECTOR_KINDS:
                _check_text_vectors(session, job, analysis, contents)
        runs = VectorRuns(
            pictures=index.run_id(AnalysisKind.VISUAL_VECTORS),
            speech=index.run_id(AnalysisKind.SPEECH_VECTORS),
            on_screen_text=index.run_id(AnalysisKind.ON_SCREEN_TEXT_VECTORS),
        )
        SearchIndexRepository(session).add_segments(index_id, contents, runs)
        logger.info("Job %s: built search index %s with %s segments", job.id, index_id, len(contents))


def _check_text_vectors(
    session: Session, job: IndexJob, analysis: UsedAnalysis, contents: list[SegmentContent]
) -> None:
    """Every text must have been dealt with. A text without a usable vector is allowed, but never silently."""
    if analysis.outcome == AnalysisOutcome.NOT_AVAILABLE:
        return
    # Without a run there was nothing to encode, so there may be no text either.
    has_run = analysis.run_id is not None
    encoded = AnalysisRepository(session).find_encoded_texts(analysis.run_id) if has_run else {}
    is_speech = analysis.kind == AnalysisKind.SPEECH_VECTORS
    hashes = {content.transcript_sha256 if is_speech else content.written_text_sha256 for content in contents}
    if not hashes - {None} <= encoded.keys():
        raise ValueError("a text of the video has no entry among the vectors")
    problems = sum(problem is not None for problem in encoded.values())
    if problems > 0:
        logger.warning(
            "Job %s: %s: %s of %s texts have no usable vector", job.id, analysis.kind, problems, len(encoded)
        )


def _lock_running_job(session: Session, job: IndexJob) -> IndexJob:
    jobs = IndexJobRepository(session)
    if not jobs.lock_running(job.id):
        raise JobNotRunningError
    return jobs.find(job.id)


def _activate_if_allowed(indexes: SearchIndexRepository, job: IndexJob, new: PublishableIndex) -> IndexOutcome:
    if new.is_simulated:
        return IndexOutcome.SIMULATED
    if indexes.activate_first(job.video_id, new.index_id, job.id):
        return IndexOutcome.PUBLISHED

    active_index_id, publishing_job_id = indexes.lock_active(job.video_id)
    active = indexes.find_publishable(active_index_id, publishing_job_id)
    outcome = decide_replacement(new, active)
    if outcome == IndexOutcome.PUBLISHED:
        indexes.replace_active(job.video_id, new.index_id, job.id)
    return outcome
