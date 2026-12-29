"""Builds the search index of a job, and makes it the active one (docs/ARCHITECTURE.md, Section 6.5).

These are two separate transactions. An index is built completely or not at all, and until it is
published no search uses it. This is only the order of the work: the rules are in search_index.py and
segment_content.py, and the SQL is in SearchIndexRepository.
"""

import logging

from sqlalchemy.orm import Session, sessionmaker

from app.indexing.analysis_results import AnalysisKind
from app.indexing.search_index import (
    IndexOutcome,
    PublishableIndex,
    SearchIndex,
    SegmentSettings,
    decide_replacement,
)
from app.indexing.segment_content import SegmentContent, ShownPicture, fill_segments
from app.indexing.segmentation import split_into_segments
from app.jobs.errors import JobNotRunningError
from app.jobs.index_job import IndexJob
from app.repositories.analysis_repository import AnalysisRepository
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.search_index_repository import SearchIndexRepository
from app.repositories.visual_evidence_repository import VisualEvidenceRepository

logger = logging.getLogger(__name__)

INDEX_STEP = "search index"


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
            index = self._describe(session, saved_job)
            indexes = SearchIndexRepository(session)
            if not index.has_analyses:
                indexes.set_job_index(job.id, job.video_id, None, IndexOutcome.NOTHING_ANALYSED)
                logger.info("Job %s: no search index, because nothing was analysed", job.id)
                return

            index_id = indexes.find(index)
            if index_id is None:
                index_id = indexes.add(index, job.id)
                contents = self._fill_segments(session, index)
                indexes.add_segments(index_id, contents, index.run_id(AnalysisKind.VISUAL_VECTORS))
                logger.info("Job %s: built search index %s with %s segments", job.id, index_id, len(contents))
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

    def _describe(self, session: Session, job: IndexJob) -> SearchIndex:
        """From what is saved for the job, and not from what the caller remembers."""
        evidence = VisualEvidenceRepository(session).find_all(job.id)
        return SearchIndex(
            video_id=job.video_id,
            video_sha256=job.video_sha256,
            duration_ms=job.duration_ms,
            settings=self._settings,
            analyses=AnalysisRepository(session).find_analyses_of_job(job.id),
            pictures=tuple(ShownPicture(kept.time_ms, kept.observed_until_ms) for kept in evidence),
            missing_picture_seconds=job.evidence_missing_seconds,
        )

    def _fill_segments(self, session: Session, index: SearchIndex) -> list[SegmentContent]:
        analyses = AnalysisRepository(session)
        speech_run_id = index.run_id(AnalysisKind.SPEECH)
        text_run_id = index.run_id(AnalysisKind.ON_SCREEN_TEXT)
        return fill_segments(
            split_into_segments(index.duration_ms, self._settings.length_ms, self._settings.overlap_ms),
            index.pictures,
            index.missing_picture_seconds,
            spoken_parts=[] if speech_run_id is None else analyses.find_spoken_parts(speech_run_id),
            picture_texts=[] if text_run_id is None else analyses.find_picture_texts(text_run_id),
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
