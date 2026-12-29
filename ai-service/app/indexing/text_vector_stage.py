"""Makes one vector for each different text of a video (docs/ARCHITECTURE.md, Section 6.6).

A slide that stays is the text of many segments, and is given to the model once.
"""

import hashlib
from collections.abc import Callable, Sequence
from threading import Event
from typing import TypeVar

from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, Provenance, TextVector, TextVectorProblem
from app.indexing.analysis_stages import VideoToAnalyse
from app.indexing.text_preparation import PreparedText, split_to_fit
from app.jobs.errors import ProcessingStoppedError
from app.ml.answer_checks import check_text_vectors, is_comparable
from app.ml.contracts import TextEncoder

# To be raised whenever the same texts and model would give other vectors than before.
TEXT_VECTOR_METHOD_VERSION = 1

# Starting values, to be measured with real models in Phase 3. The limits hold for a batch, and for the
# pieces that the model gets at once. A single longer text is a batch of its own.
TEXTS_PER_BATCH = 32
CHARACTERS_PER_BATCH = 32_000
# A text that would need more pieces gets no vector: their mean would say little, and the time has to end.
MAX_PIECES = 64

Item = TypeVar("Item")


class TextVectorStage:
    """Implements AnalysisStage for the texts of one video."""

    def __init__(
        self,
        kind: AnalysisKind,
        encoder: TextEncoder,
        texts: Sequence[PreparedText],
        texts_per_batch: int = TEXTS_PER_BATCH,
    ) -> None:
        """The texts are different from each other, and always come in the same order."""
        self.kind = kind
        self._encoder = encoder
        self._texts_per_batch = texts_per_batch
        self._batches = _group(texts, lambda text: len(text.content), texts_per_batch)
        in_this_order = "\n".join(text.sha256 for text in texts)
        self._source = f"texts={hashlib.sha256(in_this_order.encode()).hexdigest()}"

    def provenance(self, video: VideoToAnalyse) -> Provenance:
        method = (
            f"v{TEXT_VECTOR_METHOD_VERSION} document nfc halves<={MAX_PIECES} mean"
            f" batch={self._texts_per_batch}/{CHARACTERS_PER_BATCH}"
        )
        return Provenance(
            self._encoder.identity,
            method=method,
            source=self._source,
            video_sha256=video.sha256,
            dimensions=self._encoder.dimensions,
        )

    def count_batches(self, video: VideoToAnalyse) -> int:
        return len(self._batches)

    def analyse(self, video: VideoToAnalyse, number: int, stop_requested: Event) -> AnalysedBatch:
        texts = self._batches[number]
        pieces_of_texts = [split_to_fit(text.content, self._encoder.fits, MAX_PIECES) for text in texts]
        all_pieces = [piece for pieces in pieces_of_texts for piece in _with_words(pieces or [])]
        vectors = iter(self._encode(all_pieces, stop_requested))

        evidence = []
        for text, pieces in zip(texts, pieces_of_texts, strict=True):
            if pieces is None:
                evidence.append(TextVector(text.sha256, None, None, TextVectorProblem.TOO_LONG))
                continue
            vectors_of_text = [next(vectors) for _ in _with_words(pieces)]
            evidence.append(_combine(text, vectors_of_text))
        # A text can appear at many times, so the batch says only that it belongs to the whole video.
        return AnalysedBatch(number, 0, video.facts.duration_ms, self.provenance(video), tuple(evidence))

    def _encode(self, pieces: list[str], stop_requested: Event) -> list[tuple[float, ...]]:
        vectors: list[tuple[float, ...]] = []
        for group in _group(pieces, len, self._texts_per_batch):
            if stop_requested.is_set():
                raise ProcessingStoppedError
            answer = self._encoder.encode_documents(group)
            check_text_vectors(answer, group, self._encoder.dimensions)
            vectors += answer
        return vectors


def _with_words(pieces: list[str]) -> list[str]:
    """A long text can have a piece of nothing but spaces, which has no meaning to encode."""
    return [piece for piece in pieces if piece.strip() != ""]


def _combine(text: PreparedText, vectors: list[tuple[float, ...]]) -> TextVector:
    """The plain mean, as a first baseline. No piece is a small rest, so none of them needs another weight."""
    if len(vectors) == 1:
        return TextVector(text.sha256, 1, vectors[0])
    mean = tuple(sum(numbers) / len(vectors) for numbers in zip(*vectors, strict=True))
    if not is_comparable(mean):
        return TextVector(text.sha256, len(vectors), None, TextVectorProblem.NO_DIRECTION)
    return TextVector(text.sha256, len(vectors), mean)


def _group(items: Sequence[Item], size_of: Callable[[Item], int], max_count: int) -> list[list[Item]]:
    """Neighbours together, as many as the limits allow, and never an empty group."""
    groups: list[list[Item]] = []
    characters = 0
    for item in items:
        characters += size_of(item)
        is_full = not groups or len(groups[-1]) == max_count or characters > CHARACTERS_PER_BATCH
        if is_full:
            groups.append([])
            characters = size_of(item)
        groups[-1].append(item)
    return groups
