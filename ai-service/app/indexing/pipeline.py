import logging
from dataclasses import replace
from threading import Event

from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session, sessionmaker

from app.indexing.analysis_step import AnalysisStep
from app.indexing.evidence_step import EvidenceStep
from app.indexing.segmentation import split_into_segments
from app.indexing.thumbnail_maker import ThumbnailMaker
from app.indexing.video_files import VideoFiles
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import TemporaryProcessingError
from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.thumbnail_repository import ThumbnailRepository

logger = logging.getLogger(__name__)

THUMBNAIL_STEP = "thumbnail"
EVIDENCE_STEP = "visual evidence"
NOT_SAVED = "The results could not be saved."


class IndexingPipeline:
    """Everything that is done with a video. Saving the segments is added in Phase 2, step 2.12.

    What a step has found is saved at once, in a short transaction, so the backend does not have to
    wait for the slow steps. Every save can be repeated by a later attempt without harm.
    """

    def __init__(
        self,
        sessions: sessionmaker[Session],
        files: VideoFiles,
        probe: VideoProbe,
        thumbnail_maker: ThumbnailMaker,
        evidence_step: EvidenceStep,
        segment_length_ms: int,
        segment_overlap_ms: int,
        analysis_step: AnalysisStep | None,
    ) -> None:
        """analysis_step is None as long as no model exists: nothing is analysed then."""
        self._sessions = sessions
        self._files = files
        self._probe = probe
        self._thumbnail_maker = thumbnail_maker
        self._evidence_step = evidence_step
        self._segment_length_ms = segment_length_ms
        self._segment_overlap_ms = segment_overlap_ms
        self._analysis_step = analysis_step

    def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
        """Returns the job with what was found out. Raises one of the errors in app.jobs.errors."""
        video = self._files.find(job.storage_key)
        facts = self._probe.read(video, stop_requested)

        job = replace(job, duration_ms=facts.duration_ms, current_step=THUMBNAIL_STEP)
        self._save(job, jpeg=None)
        jpeg = self._thumbnail_maker.make(video, facts, stop_requested)
        if jpeg is None:
            # Not a failure: a video without a picture can still be searched.
            logger.info("Job %s: no thumbnail, because no picture was suitable or readable", job.id)
        else:
            self._save(job, jpeg)

        job = replace(job, current_step=EVIDENCE_STEP)
        self._save(job, jpeg=None)
        try:
            job = self._evidence_step.run(job, video, facts, stop_requested)
            if self._analysis_step is None:
                logger.info("Job %s: speech, text and pictures are not analysed: no model is configured", job.id)
            else:
                job = self._analysis_step.run(job, video, facts, stop_requested)
        except SQLAlchemyError as error:
            raise TemporaryProcessingError(NOT_SAVED) from error

        # Not saved yet: the same video and settings always give the same segments.
        segments = split_into_segments(facts.duration_ms, self._segment_length_ms, self._segment_overlap_ms)
        logger.info("Job %s: divided into %s segments", job.id, len(segments))
        return job

    def _save(self, job: IndexJob, jpeg: bytes | None) -> None:
        try:
            with self._sessions.begin() as session:
                is_running = IndexJobRepository(session).save_if_running(job)
                if is_running and jpeg is not None:
                    ThumbnailRepository(session).save(job.id, jpeg)
        except SQLAlchemyError as error:
            # The database is the problem and not the video.
            raise TemporaryProcessingError(NOT_SAVED) from error
