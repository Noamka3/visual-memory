"""Keeps the results of the analysis in PostgreSQL. Each method is one short transaction."""

from uuid import UUID

from sqlalchemy.orm import Session, sessionmaker

from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, AnalysisOutcome, Provenance, SavedRun
from app.jobs.errors import JobNotRunningError
from app.repositories.analysis_repository import AnalysisRepository
from app.repositories.index_job_repository import IndexJobRepository

FIRST_SOUND_TRACK = 0


class DatabaseAnalysisResults:
    """Implements AnalysisResults."""

    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self._sessions = sessions

    def begin(
        self, job_id: UUID, video_id: UUID, kind: AnalysisKind, provenance: Provenance, batch_count: int
    ) -> SavedRun:
        with self._sessions.begin() as session:
            _require_running_job(session, job_id)
            IndexJobRepository(session).set_current_step(job_id, kind)
            analyses = AnalysisRepository(session)
            run = analyses.find_or_add_run(video_id, kind, provenance, batch_count)
            if run.batch_count != batch_count:
                raise ValueError("the same video and method gave another number of batches than before")
            analyses.set_job_analysis(job_id, video_id, kind, provenance.sound_track, run.id, outcome=None)
            return SavedRun(run.id, run.batches_done, tuple(run.missing_seconds))

    def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
        with self._sessions.begin() as session:
            _require_running_job(session, job_id)
            analyses = AnalysisRepository(session)
            is_new = analyses.count_batch(run_id, batch)
            if not is_new:
                _require_earlier_batch(analyses, run_id, batch)
                return
            analyses.add_evidence(run_id, batch)
            IndexJobRepository(session).note_progress(job_id)

    def complete(self, job_id: UUID, run_id: int) -> None:
        with self._sessions.begin() as session:
            _require_running_job(session, job_id)
            analyses = AnalysisRepository(session)
            run = analyses.find_run(run_id)
            if run.batches_done != run.batch_count:
                raise ValueError("a batch is missing")
            kind = AnalysisKind(run.kind)
            analyses.set_job_analysis(job_id, run.video_id, kind, run.sound_track, run_id, AnalysisOutcome.COMPLETED)

    def skip(self, job_id: UUID, video_id: UUID, kind: AnalysisKind, outcome: AnalysisOutcome) -> None:
        with self._sessions.begin() as session:
            _require_running_job(session, job_id)
            AnalysisRepository(session).set_job_analysis(job_id, video_id, kind, FIRST_SOUND_TRACK, None, outcome)


def _require_running_job(session: Session, job_id: UUID) -> None:
    if not IndexJobRepository(session).lock_running(job_id):
        raise JobNotRunningError


def _require_earlier_batch(analyses: AnalysisRepository, run_id: int, batch: AnalysedBatch) -> None:
    is_saved_already = batch.number < analyses.find_run(run_id).batches_done
    if not is_saved_already:
        raise ValueError("a batch before this one is missing")
