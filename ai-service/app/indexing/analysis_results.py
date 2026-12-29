"""What the analysis produces, and what it needs from the place where results are kept."""

from dataclasses import dataclass
from enum import StrEnum
from typing import Protocol
from uuid import UUID

from app.ml.contracts import ModelIdentity, PictureText, PictureVector, SpokenPart


class AnalysisKind(StrEnum):
    """In the order in which they are done. Also the name of the job's current step."""

    SPEECH = "speech"
    ON_SCREEN_TEXT = "on-screen text"
    VISUAL_VECTORS = "visual vectors"


class AnalysisOutcome(StrEnum):
    """How an analysis ended, if it did not fail. A failure is one of the errors in app.jobs.errors."""

    # All of the video was analysed. That can have given no results at all: a video in which nobody speaks.
    COMPLETED = "COMPLETED"
    # The video has no sound, or no pictures.
    NOTHING_TO_ANALYSE = "NOTHING_TO_ANALYSE"
    # No model is configured. This says nothing about the video.
    NOT_AVAILABLE = "NOT_AVAILABLE"


@dataclass(frozen=True)
class Provenance:
    """Where results come from. Together with the video and the kind it is the identity of a run.

    Batches are only continued, and results only used again, if all of this is the same.
    """

    model: ModelIdentity
    # How the video is divided into batches and prepared for the model.
    method: str
    # The content that was analysed: a SHA-256, and which part of it.
    source: str
    # Of the whole file, also if source is about its pictures: an index has only results of the same content.
    video_sha256: str
    sound_track: int = 0
    # Of the vectors. None for everything else.
    dimensions: int | None = None


@dataclass(frozen=True)
class AnalysedBatch:
    # Run and number identify a batch. The times only say what it covers.
    number: int
    start_ms: int
    end_ms: int
    provenance: Provenance
    # Times in the evidence are those of the video.
    evidence: tuple[SpokenPart | PictureText | PictureVector, ...]
    # Seconds that could not be analysed. That nothing is found there proves nothing.
    missing_seconds: tuple[int, ...] = ()


@dataclass(frozen=True)
class SavedRun:
    """One model on one video, as far as it is saved."""

    id: int
    # Counted from the first batch, without a gap.
    batches_done: int = 0
    # Of all these batches together.
    missing_seconds: tuple[int, ...] = ()


class AnalysisResults(Protocol):
    """Every method is one transaction, and raises JobNotRunningError if the job no longer runs.

    A result is saved once, but it can be calculated more than once: after a crash, the batch that was
    not saved yet is given to the model again.
    """

    def begin(
        self, job_id: UUID, video_id: UUID, kind: AnalysisKind, provenance: Provenance, batch_count: int
    ) -> SavedRun:
        """Finds the run with exactly this provenance, also that of an earlier job, or makes a new one.

        Runs with another provenance stay as they are.
        """

    def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
        """Saves the evidence together with the note that the batch is done: both or neither.

        Saving a batch again changes nothing, so a save whose outcome is unknown can be repeated.
        """

    def complete(self, job_id: UUID, run_id: int) -> None:
        """Refuses a run in which a batch is missing."""

    def skip(self, job_id: UUID, video_id: UUID, kind: AnalysisKind, outcome: AnalysisOutcome) -> None:
        """Notes why there is no run."""
