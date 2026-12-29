"""What a search index is made from, and when it may replace the active one (docs/ARCHITECTURE.md, Section 6.5).

An index is one set of segments of one video. It never changes: other results or settings give another
index beside it. The active index of a video is the one that a search uses.
"""

import hashlib
from dataclasses import dataclass
from enum import StrEnum
from uuid import UUID

from app.indexing.analysis_results import AnalysisKind, AnalysisOutcome
from app.indexing.segment_content import ShownPicture

# To be raised whenever the same results and settings would give other segments than before.
SEGMENT_METHOD_VERSION = 1

# Kind and sound track.
AnalysisKey = tuple[AnalysisKind, int]


class IndexOutcome(StrEnum):
    """What became of the index of a job. The job itself succeeds in every case."""

    PUBLISHED = "PUBLISHED"
    # A job that was accepted later has published already.
    NEWER_JOB_PUBLISHED = "NEWER_JOB_PUBLISHED"
    # The active index has an analysis that this one does not have.
    WOULD_LOSE_ANALYSIS = "WOULD_LOSE_ANALYSIS"
    # Made from the made-up results of tests. The service cannot make such an index.
    SIMULATED = "SIMULATED"
    # No analysis gave results, for example because there is no model. So there is no index.
    NOTHING_ANALYSED = "NOTHING_ANALYSED"


@dataclass(frozen=True)
class SegmentSettings:
    length_ms: int
    overlap_ms: int


@dataclass(frozen=True)
class UsedAnalysis:
    """How one kind of analysis ended in a job, and the run that has its results."""

    kind: AnalysisKind
    sound_track: int
    outcome: AnalysisOutcome
    # None if there was nothing to analyse, or no model.
    run_id: int | None
    is_simulated: bool


@dataclass(frozen=True)
class SearchIndex:
    """Everything that an index is made from."""

    video_id: UUID
    video_sha256: str
    duration_ms: int
    settings: SegmentSettings
    analyses: tuple[UsedAnalysis, ...]
    pictures: tuple[ShownPicture, ...]
    missing_picture_seconds: tuple[int, ...]

    @property
    def has_analyses(self) -> bool:
        return any(analysis.run_id is not None for analysis in self.analyses)

    @property
    def is_simulated(self) -> bool:
        """The database refuses an index that mixes simulated and real results."""
        return any(analysis.is_simulated for analysis in self.analyses)

    def run_id(self, kind: AnalysisKind) -> int | None:
        """Of the first sound track, which is the only one that is analysed today."""
        for analysis in self.analyses:
            if analysis.kind == kind:
                return analysis.run_id
        return None

    @property
    def identity(self) -> str:
        """The same text for the same segments. A run never changes once it is complete, so its number is enough."""
        analyses = [
            f"{analysis.kind}/{analysis.sound_track}={analysis.run_id or analysis.outcome}"
            for analysis in self.analyses
        ]
        parts = [
            f"v{SEGMENT_METHOD_VERSION}",
            f"length={self.settings.length_ms}",
            f"overlap={self.settings.overlap_ms}",
            f"video={self.video_sha256}",
            f"duration={self.duration_ms}",
            f"pictures={self._pictures_sha256()}",
            *analyses,
        ]
        return "; ".join(parts)

    def _pictures_sha256(self) -> str:
        """Of the times. The content of the pictures belongs to the runs."""
        shown = [f"{picture.time_ms}-{picture.observed_until_ms}" for picture in self.pictures]
        missing = [f"missing {second}" for second in self.missing_picture_seconds]
        return hashlib.sha256("\n".join([*shown, *missing]).encode()).hexdigest()


@dataclass(frozen=True)
class PublishableIndex:
    """What counts when an index is published."""

    index_id: int
    # The place of its job in the order in which the jobs were accepted.
    job_order: int
    completed_analyses: frozenset[AnalysisKey]
    is_simulated: bool


def decide_replacement(new: PublishableIndex, active: PublishableIndex) -> IndexOutcome:
    """The active index is the last one that was completed, not the best one: quality is not measured here."""
    if new.job_order < active.job_order:
        return IndexOutcome.NEWER_JOB_PUBLISHED
    loses_an_analysis = not active.completed_analyses <= new.completed_analyses
    if loses_an_analysis:
        return IndexOutcome.WOULD_LOSE_ANALYSIS
    return IndexOutcome.PUBLISHED
