"""Analyses a video with the configured models, one after the other (docs/ARCHITECTURE.md, Section 6.4).

This is only the order of the work: what a batch is, is known to the stages, and how it is saved, to
AnalysisResults. A failure ends the job, but the batches that are done stay, and the next attempt
goes on after them.
"""

import hashlib
import logging
from dataclasses import replace
from pathlib import Path
from threading import Event

from sqlalchemy.orm import Session, sessionmaker

from app.indexing.analysis_results import AnalysisKind, AnalysisOutcome, AnalysisResults
from app.indexing.analysis_stages import AnalysisStage, VideoToAnalyse
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.missing_seconds import has_too_long_gap
from app.indexing.video_facts import VideoFacts
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.jobs.index_job import IndexJob
from app.ml.contracts import Picture
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.visual_evidence_repository import VisualEvidence, VisualEvidenceRepository

logger = logging.getLogger(__name__)

NOT_ANALYSED_NOW = "The video could not be analysed at the moment."
TOO_MUCH_MISSING = "Too much of the video could not be analysed."


class AnalysisStep:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        files: EvidenceFiles,
        stages: list[AnalysisStage],
        results: AnalysisResults,
    ) -> None:
        self._sessions = sessions
        self._files = files
        self._stages = {stage.kind: stage for stage in stages}
        self._results = results

    def run(self, job: IndexJob, file: Path, facts: VideoFacts, stop_requested: Event) -> IndexJob:
        """Returns the job when every analysis has an outcome. Otherwise raises one of app.jobs.errors."""
        video = self._describe(job, file, facts)
        for kind in AnalysisKind:
            stage = self._stages.get(kind)
            if stage is None:
                outcome = AnalysisOutcome.NOT_AVAILABLE
            else:
                job = self._save_current_step(job, kind)
                outcome = self._run_stage(stage, video, stop_requested)
            self._results.finish(job.id, kind, outcome)
            logger.info("Job %s: %s: %s", job.id, kind, outcome)
        return job

    def _run_stage(self, stage: AnalysisStage, video: VideoToAnalyse, stop_requested: Event) -> AnalysisOutcome:
        batch_count = stage.count_batches(video)
        if batch_count == 0:
            return AnalysisOutcome.NOTHING_TO_ANALYSE

        progress = self._results.begin(video.job_id, stage.kind, stage.provenance(video))
        missing_seconds = set(progress.missing_seconds)
        for number in range(progress.batches_done, batch_count):
            if stop_requested.is_set():
                raise ProcessingStoppedError
            try:
                batch = stage.analyse(video, number, stop_requested)
            except OSError as error:
                # A picture or the sound could not be read. The disk is the problem and not the video.
                raise TemporaryProcessingError(NOT_ANALYSED_NOW) from error
            # A stage knows only its batch, and a gap can cross the border of two.
            missing_seconds.update(batch.missing_seconds)
            if has_too_long_gap(missing_seconds):
                raise ProcessingError(TOO_MUCH_MISSING)
            self._results.save_batch(video.job_id, stage.kind, batch)
        return AnalysisOutcome.COMPLETED

    def _describe(self, job: IndexJob, file: Path, facts: VideoFacts) -> VideoToAnalyse:
        with self._sessions.begin() as session:
            evidence = VisualEvidenceRepository(session).find_all(job.id)
        pictures = tuple(Picture(kept.time_ms, self._files.path(job.id, kept.time_ms)) for kept in evidence)
        return VideoToAnalyse(job.id, file, facts, pictures, _version_of(job, evidence))

    def _save_current_step(self, job: IndexJob, kind: AnalysisKind) -> IndexJob:
        job = replace(job, current_step=kind)
        with self._sessions.begin() as session:
            IndexJobRepository(session).save_if_running(job)
        return job


def _version_of(job: IndexJob, evidence: list[VisualEvidence]) -> str:
    """Collecting the same pictures again gives the same version, so their analysis stays valid.

    The sizes of the files stand for their content: another version of ffmpeg, for example, writes
    files of other sizes.
    """
    pictures = ",".join(f"{kept.time_ms}:{kept.size_bytes}" for kept in evidence)
    fingerprint = hashlib.sha256(pictures.encode()).hexdigest()
    return f"{job.evidence_settings} pictures={fingerprint}"
