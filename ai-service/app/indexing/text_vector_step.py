"""Makes the vectors of what was said and written in a video, after its words were found.

This only collects the texts and says which analyses are possible. Batches, saving and going on after an
interruption are the work of AnalysisStep, like for every other analysis.
"""

from collections.abc import Iterable
from threading import Event

from sqlalchemy.orm import Session, sessionmaker

from app.indexing.analysis_results import (
    EVIDENCE_KINDS,
    SOURCES_OF_TEXT_VECTORS,
    TEXT_VECTOR_KINDS,
    AnalysisKind,
    AnalysisOutcome,
    AnalysisResults,
)
from app.indexing.analysis_stages import AnalysisStage, VideoToAnalyse
from app.indexing.analysis_step import AnalysisStep
from app.indexing.search_index import SearchIndex, SegmentSettings
from app.indexing.segment_content import SegmentContent
from app.indexing.segment_source import describe_index, read_segments
from app.indexing.text_preparation import PreparedText, prepare_text
from app.indexing.text_vector_stage import TEXTS_PER_BATCH, TextVectorStage
from app.ml.contracts import TextEncoder
from app.repositories.index_job_repository import IndexJobRepository


class TextVectorStep:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        results: AnalysisResults,
        settings: SegmentSettings,
        encoder: TextEncoder | None,
        allow_simulated_models: bool = False,
        texts_per_batch: int = TEXTS_PER_BATCH,
    ) -> None:
        self._sessions = sessions
        self._results = results
        self._settings = settings
        self._encoder = encoder
        self._allow_simulated_models = allow_simulated_models
        self._texts_per_batch = texts_per_batch

    def run(self, video: VideoToAnalyse, stop_requested: Event) -> None:
        """Call it when the evidence is complete, and before the index is built."""
        stages = [] if self._encoder is None else self._make_stages(video, self._encoder)
        step = AnalysisStep(TEXT_VECTOR_KINDS, stages, self._results, self._allow_simulated_models)
        step.run(video, stop_requested)

    def _make_stages(self, video: VideoToAnalyse, encoder: TextEncoder) -> list[AnalysisStage]:
        with self._sessions.begin() as session:
            job = IndexJobRepository(session).find(video.job_id)
            source = describe_index(session, job, self._settings, EVIDENCE_KINDS)
            segments = read_segments(session, source)
        return [
            TextVectorStage(kind, encoder, _different_texts(kind, segments), self._texts_per_batch)
            for kind in TEXT_VECTOR_KINDS
            # Without a model for speech nobody knows what was said. That is not "nothing was said".
            if _is_known(source, SOURCES_OF_TEXT_VECTORS[kind])
        ]


def _is_known(source: SearchIndex, kind: AnalysisKind) -> bool:
    outcomes = {analysis.kind: analysis.outcome for analysis in source.analyses}
    return outcomes[kind] != AnalysisOutcome.NOT_AVAILABLE


def _different_texts(kind: AnalysisKind, segments: Iterable[SegmentContent]) -> list[PreparedText]:
    """In the order in which they first appear."""
    is_speech = kind == AnalysisKind.SPEECH_VECTORS
    texts = (segment.transcript if is_speech else segment.written_text for segment in segments)
    return list(dict.fromkeys(prepare_text(text) for text in texts if text is not None))
