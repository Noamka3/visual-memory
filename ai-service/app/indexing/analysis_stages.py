"""One stage for each kind of analysis: it divides a video into batches and gives them to its model.

A batch is identified by its number. The same video and settings always give the same batches, so an
interrupted analysis can go on with the first batch that is not done.
"""

from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass, replace
from threading import Event
from typing import Protocol
from uuid import UUID

from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, Provenance
from app.indexing.audio_extractor import AUDIO_METHOD_VERSION, AudioExtractor
from app.indexing.video_facts import VideoFacts
from app.indexing.video_files import SourceVideo
from app.jobs.errors import TemporaryProcessingError
from app.ml.answer_checks import check_picture_texts, check_picture_vectors, check_spoken_parts
from app.ml.contracts import (
    ImageEncoder,
    ModelIdentity,
    Picture,
    SpeechRecognizer,
    TextDetector,
)

# Starting values, to be measured with real models in Phase 3.
AUDIO_BATCH_MS = 5 * 60 * 1000
PICTURES_PER_BATCH = 16

# To be raised when results that were made from the same pictures must not be used again. 2: since then
# it is checked that the pictures did not change.
PICTURE_METHOD_VERSION = 2
PICTURES_CHANGED = "The pictures of the video changed while they were analysed."


@dataclass(frozen=True)
class VideoToAnalyse:
    job_id: UUID
    video_id: UUID
    source: SourceVideo
    sha256: str
    facts: VideoFacts
    # The visual evidence, in the order of time. Only the paths: a model opens the pictures of its batch.
    pictures: tuple[Picture, ...]
    # Of their times and their content, in this order.
    pictures_sha256: str


class AnalysisStage(Protocol):
    @property
    def kind(self) -> AnalysisKind: ...

    def provenance(self, video: VideoToAnalyse) -> Provenance: ...

    def count_batches(self, video: VideoToAnalyse) -> int:
        """0 if the video has nothing for this stage."""

    def analyse(self, video: VideoToAnalyse, number: int, stop_requested: Event) -> AnalysedBatch:
        """number starts at 0. The evidence is checked."""


class SpeechStage:
    kind = AnalysisKind.SPEECH

    def __init__(self, recognizer: SpeechRecognizer, audio: AudioExtractor, batch_ms: int = AUDIO_BATCH_MS) -> None:
        _check_batch_size(batch_ms)
        self._recognizer = recognizer
        self._audio = audio
        self._batch_ms = batch_ms

    def provenance(self, video: VideoToAnalyse) -> Provenance:
        facts = video.facts
        return Provenance(
            self._recognizer.identity,
            method=f"v{AUDIO_METHOD_VERSION} batch={self._batch_ms} decoder={self._audio.decoder_identity}",
            source=f"video={video.sha256} stream={facts.sound_index} start={facts.start_ms} end={facts.duration_ms}",
            video_sha256=video.sha256,
        )

    def count_batches(self, video: VideoToAnalyse) -> int:
        if not video.facts.has_audio:
            return 0
        return len(self._starts_ms(video.facts))

    def analyse(self, video: VideoToAnalyse, number: int, stop_requested: Event) -> AnalysedBatch:
        start_ms = self._starts_ms(video.facts)[number]
        end_ms = min(start_ms + self._batch_ms, video.facts.duration_ms)
        with self._audio.extract(
            video.job_id, video.source.file, video.facts, start_ms, end_ms, stop_requested
        ) as sound:
            # Without sound there is only the silence that was filled in, and nothing to ask the model.
            parts = self._recognizer.transcribe(sound.clip) if sound.has_sound else []
            check_spoken_parts(parts, sound.clip)

        offset_ms = sound.clip.start_ms
        evidence = tuple(
            replace(part, start_ms=offset_ms + part.start_ms, end_ms=offset_ms + part.end_ms) for part in parts
        )
        return AnalysedBatch(number, start_ms, end_ms, self.provenance(video), evidence, sound.missing_seconds)

    def _starts_ms(self, facts: VideoFacts) -> range:
        return range(facts.start_ms, facts.duration_ms, self._batch_ms)


class OnScreenTextStage:
    kind = AnalysisKind.ON_SCREEN_TEXT

    def __init__(self, detector: TextDetector, pictures_per_batch: int = PICTURES_PER_BATCH) -> None:
        self._detector = detector
        self._batches = PictureBatches(pictures_per_batch)

    def provenance(self, video: VideoToAnalyse) -> Provenance:
        return self._batches.provenance(self._detector.identity, video)

    def count_batches(self, video: VideoToAnalyse) -> int:
        return self._batches.count(video)

    def analyse(self, video: VideoToAnalyse, number: int, stop_requested: Event) -> AnalysedBatch:
        with self._batches.unchanged_pictures(video, number) as pictures:
            texts = self._detector.read(pictures)
            check_picture_texts(texts, pictures)
        return AnalysedBatch(
            number, pictures[0].time_ms, pictures[-1].time_ms + 1, self.provenance(video), tuple(texts)
        )


class VisualVectorStage:
    kind = AnalysisKind.VISUAL_VECTORS

    def __init__(self, encoder: ImageEncoder, pictures_per_batch: int = PICTURES_PER_BATCH) -> None:
        self._encoder = encoder
        self._batches = PictureBatches(pictures_per_batch)

    def provenance(self, video: VideoToAnalyse) -> Provenance:
        provenance = self._batches.provenance(self._encoder.identity, video)
        # Vectors of different sizes cannot be compared with each other.
        return replace(provenance, dimensions=self._encoder.dimensions)

    def count_batches(self, video: VideoToAnalyse) -> int:
        return self._batches.count(video)

    def analyse(self, video: VideoToAnalyse, number: int, stop_requested: Event) -> AnalysedBatch:
        with self._batches.unchanged_pictures(video, number) as pictures:
            vectors = self._encoder.encode(pictures)
            check_picture_vectors(vectors, pictures, self._encoder.dimensions)
        return AnalysedBatch(
            number, pictures[0].time_ms, pictures[-1].time_ms + 1, self.provenance(video), tuple(vectors)
        )


class PictureBatches:
    """The same number of pictures in every batch, and the rest in the last one."""

    def __init__(self, pictures_per_batch: int) -> None:
        _check_batch_size(pictures_per_batch)
        self._size = pictures_per_batch

    def count(self, video: VideoToAnalyse) -> int:
        return len(range(0, len(video.pictures), self._size))

    @contextmanager
    def unchanged_pictures(self, video: VideoToAnalyse, number: int) -> Iterator[list[Picture]]:
        """The pictures of one batch. If one of them has changed, what was made from them is refused."""
        first = number * self._size
        pictures = list(video.pictures[first : first + self._size])
        try:
            yield pictures
        finally:
            # After a failure too: a damaged picture can be its reason, and then it is no fault of the video.
            if any(picture.has_changed() for picture in pictures):
                raise TemporaryProcessingError(PICTURES_CHANGED)

    def provenance(self, model: ModelIdentity, video: VideoToAnalyse) -> Provenance:
        return Provenance(
            model,
            method=f"v{PICTURE_METHOD_VERSION} batch={self._size}",
            source=f"pictures={video.pictures_sha256}",
            video_sha256=video.sha256,
        )


def _check_batch_size(size: int) -> None:
    if size < 1:
        raise ValueError("a batch must contain something")
