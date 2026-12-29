"""Reads what was found out about a video, and divides it into segments.

The vectors of the text and the index are both made from these segments. Reading again gives the same.
"""

from sqlalchemy.orm import Session

from app.indexing.analysis_results import AnalysisKind
from app.indexing.search_index import SearchIndex, SegmentSettings
from app.indexing.segment_content import SegmentContent, ShownPicture, fill_segments
from app.indexing.segmentation import split_into_segments
from app.jobs.index_job import IndexJob
from app.repositories.analysis_repository import AnalysisRepository
from app.repositories.visual_evidence_repository import VisualEvidenceRepository


def describe_index(
    session: Session, job: IndexJob, settings: SegmentSettings, kinds: tuple[AnalysisKind, ...]
) -> SearchIndex:
    """From what is saved for the job. Raises ValueError unless each of these analyses has ended."""
    evidence = VisualEvidenceRepository(session).find_all(job.id)
    return SearchIndex(
        video_id=job.video_id,
        video_sha256=job.video_sha256,
        duration_ms=job.duration_ms,
        settings=settings,
        analyses=AnalysisRepository(session).find_analyses_of_job(job.id, kinds),
        pictures=tuple(ShownPicture(kept.time_ms, kept.observed_until_ms) for kept in evidence),
        missing_picture_seconds=job.evidence_missing_seconds,
    )


def read_segments(session: Session, index: SearchIndex) -> list[SegmentContent]:
    analyses = AnalysisRepository(session)
    speech_run_id = index.run_id(AnalysisKind.SPEECH)
    text_run_id = index.run_id(AnalysisKind.ON_SCREEN_TEXT)
    return fill_segments(
        split_into_segments(index.duration_ms, index.settings.length_ms, index.settings.overlap_ms),
        index.pictures,
        index.missing_picture_seconds,
        spoken_parts=[] if speech_run_id is None else analyses.find_spoken_parts(speech_run_id),
        picture_texts=[] if text_run_id is None else analyses.find_picture_texts(text_run_id),
    )
