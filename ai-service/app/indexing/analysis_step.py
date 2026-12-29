"""Runs some kinds of analysis for a video, one after the other (docs/ARCHITECTURE.md, Section 6.4).

This is only the order of the work: what a batch is, is known to the stages, and how it is saved, to
AnalysisResults. A failure ends the attempt, but the batches that are saved stay, and the next attempt
goes on after them.
"""

import logging
from threading import Event

from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, AnalysisOutcome, AnalysisResults
from app.indexing.analysis_stages import AnalysisStage, VideoToAnalyse
from app.indexing.missing_seconds import has_too_long_gap
from app.indexing.video_files import VIDEO_CHANGED
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError

logger = logging.getLogger(__name__)

NOT_ANALYSED_NOW = "The video could not be analysed at the moment."
TOO_MUCH_MISSING = "Too much of the video could not be analysed."


class SimulatedModelError(Exception):
    def __init__(self) -> None:
        super().__init__("Simulated models are only for tests.")


class AnalysisStep:
    def __init__(
        self,
        kinds: tuple[AnalysisKind, ...],
        stages: list[AnalysisStage],
        results: AnalysisResults,
        allow_simulated_models: bool = False,
    ) -> None:
        """Only these kinds are done, and noted as not available if they have no stage. What a job has noted
        about other kinds stays as it is.

        Only tests allow simulated models. The service refuses them before anything is saved.
        """
        self._kinds = kinds
        self._stages = {stage.kind: stage for stage in stages}
        if not self._stages.keys() <= set(kinds):
            raise ValueError("a stage does not belong to these kinds of analysis")
        self._results = results
        self._allow_simulated_models = allow_simulated_models

    def run(self, video: VideoToAnalyse, stop_requested: Event) -> None:
        """Returns when each of these analyses has an outcome. Otherwise raises one of app.jobs.errors."""
        for kind in self._kinds:
            stage = self._stages.get(kind)
            if stage is None:
                outcome = AnalysisOutcome.NOT_AVAILABLE
                self._results.skip(video.job_id, video.video_id, kind, outcome)
            elif stage.count_batches(video) == 0:
                outcome = AnalysisOutcome.NOTHING_TO_ANALYSE
                self._results.skip(video.job_id, video.video_id, kind, outcome)
            else:
                outcome = AnalysisOutcome.COMPLETED
                self._run_stage(stage, video, stop_requested)
            logger.info("Job %s: %s: %s", video.job_id, kind, outcome)

    def _run_stage(self, stage: AnalysisStage, video: VideoToAnalyse, stop_requested: Event) -> None:
        provenance = stage.provenance(video)
        if provenance.model.is_simulated and not self._allow_simulated_models:
            raise SimulatedModelError

        batch_count = stage.count_batches(video)
        run = self._results.begin(video.job_id, video.video_id, stage.kind, provenance, batch_count)
        missing_seconds = set(run.missing_seconds)
        for number in range(run.batches_done, batch_count):
            if stop_requested.is_set():
                raise ProcessingStoppedError
            batch = self._analyse(stage, video, number, stop_requested)
            if batch.provenance != provenance:
                raise ValueError("the model changed while it was used")
            # A stage knows only its batch, and a gap can cross the border of two.
            missing_seconds.update(batch.missing_seconds)
            if has_too_long_gap(missing_seconds):
                raise ProcessingError(TOO_MUCH_MISSING)
            self._results.save_batch(video.job_id, run.id, batch)
        self._results.complete(video.job_id, run.id)

    def _analyse(
        self, stage: AnalysisStage, video: VideoToAnalyse, number: int, stop_requested: Event
    ) -> AnalysedBatch:
        """What comes out of a file that changes meanwhile is not used."""
        try:
            batch = stage.analyse(video, number, stop_requested)
        except OSError as error:
            # A picture or the sound could not be read. The disk is the problem and not the video.
            raise TemporaryProcessingError(NOT_ANALYSED_NOW) from error
        if video.source.has_changed():
            raise TemporaryProcessingError(VIDEO_CHANGED)
        return batch
