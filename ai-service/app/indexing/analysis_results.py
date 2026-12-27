"""What the analysis produces, and what it needs from the place where results are kept.

The database tables come in step 2.12. Until then only the tests have an implementation.
"""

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
    """Where results come from. Results with another provenance must not be continued or mixed."""

    model: ModelIdentity
    # How the video is divided and prepared for the model.
    method: str
    # Which sound or pictures were analysed.
    source: str


@dataclass(frozen=True)
class AnalysedBatch:
    # Job, kind of analysis and number identify a batch. The times only say what it covers.
    number: int
    start_ms: int
    end_ms: int
    provenance: Provenance
    # Times in the evidence are those of the video.
    evidence: tuple[SpokenPart | PictureText | PictureVector, ...]
    # Seconds that could not be analysed. That nothing is found there proves nothing.
    missing_seconds: tuple[int, ...] = ()


@dataclass(frozen=True)
class SavedProgress:
    # Counted from the first batch, without a gap.
    batches_done: int = 0
    # Of all these batches together.
    missing_seconds: tuple[int, ...] = ()


class AnalysisResults(Protocol):
    def begin(self, job_id: UUID, kind: AnalysisKind, provenance: Provenance) -> SavedProgress:
        """Returns what is done already. Results with another provenance are removed, and do not count."""

    def save_batch(self, job_id: UUID, kind: AnalysisKind, batch: AnalysedBatch) -> None:
        """Saves the evidence and the note that the batch is done together: both or neither.

        Saving a batch again changes nothing, so a save whose outcome is unknown can be repeated. A
        batch with another provenance than the one in begin is refused.
        """

    def finish(self, job_id: UUID, kind: AnalysisKind, outcome: AnalysisOutcome) -> None:
        """After any outcome but COMPLETED, there is no evidence of this kind."""
