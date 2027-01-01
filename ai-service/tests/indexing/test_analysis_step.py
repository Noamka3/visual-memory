"""The order of the analysis, with made-up stages and results in memory: no database, file or program."""

import gc
import tracemalloc
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import replace
from pathlib import Path
from threading import Event
from uuid import UUID, uuid4

import pytest

from app.indexing.analysis_results import (
    EVIDENCE_KINDS,
    TEXT_VECTOR_KINDS,
    AnalysedBatch,
    AnalysisKind,
    AnalysisOutcome,
    Provenance,
    SavedRun,
)
from app.indexing.analysis_stages import (
    AnalysisStage,
    OnScreenTextStage,
    SpeechStage,
    VideoToAnalyse,
    VisualVectorStage,
)
from app.indexing.analysis_step import NOT_ANALYSED_NOW, TOO_MUCH_MISSING, AnalysisStep, SimulatedModelError
from app.indexing.audio_extractor import ExtractedSound
from app.indexing.video_facts import AudioTrack, VideoFacts
from app.indexing.video_files import VIDEO_CHANGED, SourceVideo
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.ml.contracts import AudioClip, Picture, PictureText, PictureVector, SpokenPart, calculate_sha256
from tests.fakes.models import FakeImageEncoder, FakeSpeechRecognizer, FakeTextDetector, simulated
from tests.fakes.results import InMemoryAnalysisResults

SPEECH, TEXT, VECTORS = AnalysisKind.SPEECH, AnalysisKind.ON_SCREEN_TEXT, AnalysisKind.VISUAL_VECTORS
HOUR_MS = 3_600_000


@pytest.fixture
def video(tmp_path: Path) -> VideoToAnalyse:
    return video_of(tmp_path, duration_ms=9000, picture_count=0)


def video_of(folder: Path, duration_ms: int, picture_count: int, has_sound: bool = True) -> VideoToAnalyse:
    file = folder / "video"
    file.write_bytes(b"video")
    facts = VideoFacts(
        *(0, duration_ms, 0, (0, 1), 64, 48, 0, None, None, None, None),
        audio_tracks=(AudioTrack(None, None, None),) if has_sound else (),
        subtitle_tracks=(),
    )
    # Every picture is the same file: only their number and times matter here.
    file_sha256 = calculate_sha256(file)
    pictures = tuple(Picture(number * 2000, file, file_sha256) for number in range(picture_count))
    return VideoToAnalyse(uuid4(), uuid4(), SourceVideo.look_at(file), "a" * 64, facts, pictures, "b" * 64)


class MadeUpStage:
    """Three batches. An action can be given for each, which fails or changes something."""

    kind = SPEECH

    def __init__(
        self, actions: dict[int, Callable[[], None]] | None = None, missing: tuple[tuple[int, ...], ...] = ((), (), ())
    ) -> None:
        self.identity = simulated("made-up")
        self.analysed: list[int] = []
        self._actions = actions or {}
        self._missing = missing

    def provenance(self, video: VideoToAnalyse) -> Provenance:
        return Provenance(self.identity, method="three", source="made up", video_sha256="0" * 64)

    def count_batches(self, video: VideoToAnalyse) -> int:
        return 3

    def analyse(self, video: VideoToAnalyse, number: int, stop_requested: Event) -> AnalysedBatch:
        self.analysed.append(number)
        self._actions.pop(number, lambda: None)()
        part = SpokenPart(number * 1000, number * 1000 + 1, f"[simulated {number}]")
        return AnalysedBatch(number, 0, 1, self.provenance(video), (part,), self._missing[number])


def fail_with(error: Exception) -> Callable[[], None]:
    def action() -> None:
        raise error

    return action


def step(stage: AnalysisStage, results: InMemoryAnalysisResults) -> AnalysisStep:
    return AnalysisStep(EVIDENCE_KINDS, [stage], results, allow_simulated_models=True)


def test_simulated_models_are_refused_unless_allowed(video: VideoToAnalyse) -> None:
    stage, results = MadeUpStage(), InMemoryAnalysisResults()

    with pytest.raises(SimulatedModelError):
        AnalysisStep(EVIDENCE_KINDS, [stage], results).run(video, Event())

    assert stage.analysed == []
    assert results.outcome(video.job_id, SPEECH) is None


def test_a_real_model_needs_no_permission(video: VideoToAnalyse) -> None:
    stage, results = MadeUpStage(), InMemoryAnalysisResults()
    stage.identity = replace(stage.identity, is_simulated=False)

    AnalysisStep(EVIDENCE_KINDS, [stage], results).run(video, Event())

    assert results.outcome(video.job_id, SPEECH) == AnalysisOutcome.COMPLETED


@pytest.mark.parametrize(
    ("error", "expected", "text"),
    [
        (TemporaryProcessingError("full"), TemporaryProcessingError, "full"),
        (ProcessingError("damaged"), ProcessingError, "damaged"),
        (OSError("disk"), TemporaryProcessingError, NOT_ANALYSED_NOW),
        (ProcessingStoppedError(), ProcessingStoppedError, ""),
        (RuntimeError("unknown"), RuntimeError, "unknown"),
    ],
)
def test_after_a_failure_only_the_missing_batches_are_analysed(
    video: VideoToAnalyse, error: Exception, expected: type[Exception], text: str
) -> None:
    stage, results = MadeUpStage({1: fail_with(error)}), InMemoryAnalysisResults()

    with pytest.raises(expected) as caught:
        step(stage, results).run(video, Event())
    assert str(caught.value) == text
    assert results.outcome(video.job_id, SPEECH) is None

    step(stage, results).run(video, Event())
    assert stage.analysed == [0, 1, 1, 2]
    assert len(results.evidence(video.job_id, SPEECH)) == 3
    assert results.outcome(video.job_id, SPEECH) == AnalysisOutcome.COMPLETED


def test_a_shutdown_is_noticed_between_two_batches(video: VideoToAnalyse) -> None:
    stop_requested = Event()
    stage, results = MadeUpStage({1: stop_requested.set}), InMemoryAnalysisResults()

    with pytest.raises(ProcessingStoppedError):
        step(stage, results).run(video, stop_requested)

    assert stage.analysed == [0, 1]
    assert len(results.evidence(video.job_id, SPEECH)) == 2, "the batch that was running is saved"


def test_what_was_made_from_a_changing_video_is_not_saved(video: VideoToAnalyse) -> None:
    results = InMemoryAnalysisResults()
    stage = MadeUpStage({1: lambda: video.source.file.write_bytes(b"another video")})

    with pytest.raises(TemporaryProcessingError, match=VIDEO_CHANGED):
        step(stage, results).run(video, Event())

    assert len(results.evidence(video.job_id, SPEECH)) == 1


def test_a_model_that_changes_while_it_is_used_is_refused(video: VideoToAnalyse) -> None:
    stage, results = MadeUpStage(), InMemoryAnalysisResults()

    def change_the_model() -> None:
        stage.identity = replace(stage.identity, version="2")

    stage._actions[1] = change_the_model
    with pytest.raises(ValueError, match="changed"):
        step(stage, results).run(video, Event())

    assert len(results.evidence(video.job_id, SPEECH)) == 1


def test_a_long_gap_is_noticed_across_two_batches_and_two_attempts(video: VideoToAnalyse) -> None:
    """Three missing seconds are acceptable in each batch, and six in a row are not."""
    stage = MadeUpStage({1: fail_with(OSError())}, missing=((1, 2, 3), (4, 5, 6), ()))
    results = InMemoryAnalysisResults()
    with pytest.raises(TemporaryProcessingError):
        step(stage, results).run(video, Event())

    with pytest.raises(ProcessingError, match=TOO_MUCH_MISSING):
        step(stage, results).run(video, Event())


def test_without_models_and_without_material_the_reason_is_noted(tmp_path: Path) -> None:
    video = video_of(tmp_path, duration_ms=9000, picture_count=0, has_sound=False)
    results = InMemoryAnalysisResults()
    stages = [SpeechStage(FakeSpeechRecognizer(), NoSound()), OnScreenTextStage(FakeTextDetector())]

    AnalysisStep(EVIDENCE_KINDS, stages, results, allow_simulated_models=True).run(video, Event())

    assert [results.outcome(video.job_id, kind) for kind in EVIDENCE_KINDS] == [
        AnalysisOutcome.NOTHING_TO_ANALYSE,
        AnalysisOutcome.NOTHING_TO_ANALYSE,
        AnalysisOutcome.NOT_AVAILABLE,
    ]


# --- What the identity of the pictures and the sound consists of -----------------------------------


def test_everything_that_changes_the_batches_is_part_of_the_identity(tmp_path: Path) -> None:
    video = video_of(tmp_path, duration_ms=9000, picture_count=40)
    speech, text = SpeechStage(FakeSpeechRecognizer(), NoSound()), OnScreenTextStage(FakeTextDetector())
    vectors = VisualVectorStage(FakeImageEncoder())

    other_video = replace(video, sha256="c" * 64)
    shorter = replace(video, facts=replace(video.facts, duration_ms=8000))
    starts_later = replace(video, facts=replace(video.facts, start_ms=100))
    other_stream = replace(video, facts=replace(video.facts, stream_indexes=(0, 2)))
    for changed in (other_video, shorter, starts_later, other_stream):
        assert speech.provenance(changed) != speech.provenance(video)
    of_another_decoder = SpeechStage(FakeSpeechRecognizer(), NoSound("another decoder"))
    assert of_another_decoder.provenance(video) != speech.provenance(video)

    other_pictures = replace(video, pictures_sha256="c" * 64)
    for stage in (text, vectors):
        assert stage.provenance(other_pictures) != stage.provenance(video)
        # The pictures are the same, but an index may only have results of one and the same file.
        assert stage.provenance(other_video) != stage.provenance(video)

    other_batches = [
        SpeechStage(FakeSpeechRecognizer(), NoSound(), batch_ms=1000).provenance(video),
        OnScreenTextStage(FakeTextDetector(), pictures_per_batch=5).provenance(video),
        VisualVectorStage(FakeImageEncoder(), pictures_per_batch=5).provenance(video),
        VisualVectorStage(FakeImageEncoder(dimensions=9)).provenance(video),
    ]
    present = [speech.provenance(video), text.provenance(video), vectors.provenance(video), vectors.provenance(video)]
    assert all(other != now for other, now in zip(other_batches, present, strict=True))


# --- Long videos -----------------------------------------------------------------------------------


class NoSound:
    """Stands in for AudioExtractor."""

    def __init__(self, decoder_identity: str = "a decoder") -> None:
        self.decoder_identity = decoder_identity

    @contextmanager
    def extract(
        self, job_id: UUID, video: Path, facts: VideoFacts, start_ms: int, end_ms: int, stop_requested: Event
    ) -> Iterator[ExtractedSound]:
        yield ExtractedSound(AudioClip(video, start_ms, end_ms), has_sound=True, missing_seconds=())


def count_results_in_memory() -> int:
    """All results that exist anywhere in this process, whoever holds them."""
    kinds = (AnalysedBatch, SpokenPart, PictureText, PictureVector)
    return sum(isinstance(thing, kinds) for thing in gc.get_objects())


class ForgettingResults:
    """Keeps nothing. So a result that still exists later is held by the code under test."""

    def __init__(self) -> None:
        self.batch_counts = {kind: 0 for kind in EVIDENCE_KINDS}
        self.most_results = 0

    def begin(
        self, job_id: UUID, video_id: UUID, kind: AnalysisKind, provenance: Provenance, batch_count: int
    ) -> SavedRun:
        self._kind = kind
        return SavedRun(id=1)

    def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
        self.batch_counts[self._kind] += 1
        # Going through the whole memory is slow, so not for every batch.
        if self.batch_counts[self._kind] % 48 == 0:
            self.most_results = max(self.most_results, count_results_in_memory())

    def complete(self, job_id: UUID, run_id: int) -> None:
        pass


class LongSpeech(FakeSpeechRecognizer):
    """Without a real file: twenty parts in every clip."""

    def transcribe(self, clip: AudioClip) -> list[SpokenPart]:
        return [SpokenPart(second * 1000, second * 1000 + 500, f"[simulated {second}]") for second in range(20)]


class LongText(FakeTextDetector):
    def read(self, pictures: list[Picture]) -> list[PictureText]:
        self.calls.clear()
        return super().read(pictures)


class LongVectors(FakeImageEncoder):
    def __init__(self, picture: Path) -> None:
        super().__init__(dimensions=768)
        self._picture = picture

    def encode(self, pictures: list[Picture]) -> list[PictureVector]:
        self.calls.clear()
        return super().encode([replace(picture, file=self._picture) for picture in pictures])


def test_twelve_hours_are_analysed_with_one_batch_in_memory(tmp_path: Path) -> None:
    """A picture every two seconds, as in a film."""
    video = video_of(tmp_path, 12 * HOUR_MS, picture_count=6 * HOUR_MS // 1000)
    results = ForgettingResults()
    stages = [
        SpeechStage(LongSpeech(), NoSound()),
        OnScreenTextStage(LongText()),
        VisualVectorStage(LongVectors(video.source.file)),
    ]
    results_before = count_results_in_memory()

    tracemalloc.start()
    try:
        AnalysisStep(EVIDENCE_KINDS, stages, results, allow_simulated_models=True).run(video, Event())
        peak_bytes = tracemalloc.get_traced_memory()[1]
    finally:
        tracemalloc.stop()

    assert results.batch_counts == {SPEECH: 144, TEXT: 1350, VECTORS: 1350}
    # One batch has at most twenty results. The rest is what a model answered just before.
    assert results.most_results - results_before <= 60
    # All vectors together would need more than 500 MB.
    assert peak_bytes < 5_000_000, peak_bytes


# --- Which analyses a step is responsible for ------------------------------------------------------


def test_a_second_step_leaves_the_outcomes_of_the_first_one_alone(tmp_path: Path) -> None:
    video = video_of(tmp_path, duration_ms=9000, picture_count=3)
    results = InMemoryAnalysisResults()
    text = OnScreenTextStage(FakeTextDetector())

    AnalysisStep(EVIDENCE_KINDS, [text], results, allow_simulated_models=True).run(video, Event())
    AnalysisStep(TEXT_VECTOR_KINDS, [], results).run(video, Event())

    outcomes = {kind: results.outcome(video.job_id, kind) for kind in AnalysisKind}
    assert outcomes == {
        SPEECH: AnalysisOutcome.NOT_AVAILABLE,
        TEXT: AnalysisOutcome.COMPLETED,
        VECTORS: AnalysisOutcome.NOT_AVAILABLE,
        AnalysisKind.SPEECH_VECTORS: AnalysisOutcome.NOT_AVAILABLE,
        AnalysisKind.ON_SCREEN_TEXT_VECTORS: AnalysisOutcome.NOT_AVAILABLE,
    }


def test_a_stage_of_another_step_is_refused_and_not_left_out_silently() -> None:
    with pytest.raises(ValueError, match="does not belong"):
        AnalysisStep(TEXT_VECTOR_KINDS, [OnScreenTextStage(FakeTextDetector())], InMemoryAnalysisResults())
