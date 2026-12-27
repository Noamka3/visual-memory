"""The whole way of a video through the analysis: real database, worker, ffmpeg and files, simulated models.

The results are kept in memory, so these tests show that an analysis goes on after a failure or a
shutdown, and not yet after the end of the process. That comes with the tables of step 2.12.
"""

import gc
import tracemalloc
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import replace
from datetime import UTC, datetime
from pathlib import Path
from threading import Event
from uuid import UUID

import pytest
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, AnalysisOutcome, Provenance, SavedProgress
from app.indexing.analysis_stages import AnalysisStage, OnScreenTextStage, SpeechStage, VisualVectorStage
from app.indexing.analysis_step import NOT_ANALYSED_NOW, TOO_MUCH_MISSING, AnalysisStep
from app.indexing.audio_extractor import AudioExtractor, ExtractedSound
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.evidence_step import EvidenceLimits, EvidenceStep
from app.indexing.external_program import find_required_program
from app.indexing.frame_extractor import FrameExtractor
from app.indexing.frame_selection import SelectionRule
from app.indexing.pipeline import NOT_SAVED, IndexingPipeline
from app.indexing.thumbnail_maker import ThumbnailMaker
from app.indexing.video_facts import AudioTrack, VideoFacts
from app.indexing.video_files import VideoFiles
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.jobs.index_job import IndexJob, JobStatus
from app.jobs.worker import IndexJobWorker
from app.ml.answer_checks import INVALID_ANSWER
from app.ml.contracts import AudioClip, Picture, PictureText, PictureVector, SpokenPart
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.visual_evidence_repository import VisualEvidence, VisualEvidenceRepository
from tests.fakes.models import FakeImageEncoder, FakeSpeechRecognizer, FakeTextDetector
from tests.fakes.results import InMemoryAnalysisResults
from tests.indexing.media import ffmpeg
from tests.indexing.pictures import make_video_of, slide
from tests.integration.worker_helpers import add_job, stored

pytestmark = pytest.mark.integration

SPEECH, TEXT, VECTORS = AnalysisKind.SPEECH, AnalysisKind.ON_SCREEN_TEXT, AnalysisKind.VISUAL_VECTORS
# Where Service keeps the model of each kind.
ATTRIBUTES = {SPEECH: "speech", TEXT: "text", VECTORS: "vectors"}
SECONDS = 10
ALL_TIMES = [number * 1000 for number in range(SECONDS)]


@pytest.fixture
def silent_video(tmp_path: Path) -> Path:
    """Ten slides of one second each, so ten pictures of evidence."""
    slides = [(slide(paper=250, ink=20, seed=number), 1) for number in range(SECONDS)]
    return make_video_of(slides, tmp_path / "silent.mp4")


@pytest.fixture
def video(tmp_path: Path, silent_video: Path) -> Path:
    """The same with a short tone at the beginning of every second."""
    tones = f"aevalsrc='sin(2*PI*1000*t)*lt(mod(t,1),0.2)':s=44100:d={SECONDS}"
    path = tmp_path / "video.mp4"
    ffmpeg("-i", silent_video, "-f", "lavfi", "-i", tones, "-c:v", "copy", "-c:a", "aac", path)
    return path


class Service:
    """A worker with simulated models, its storage and its results. attempt() is one run of the job."""

    def __init__(self, sessions: sessionmaker[Session], tmp_path: Path) -> None:
        self.sessions = sessions
        self.storage = tmp_path / "storage"
        self.files = EvidenceFiles(tmp_path / "evidence")
        self.results = InMemoryAnalysisResults()
        self.speech = FakeSpeechRecognizer()
        self.text = FakeTextDetector()
        self.vectors = FakeImageEncoder()

    def add(self, video: Path) -> IndexJob:
        job = add_job(self.sessions)
        file = self.storage / job.storage_key
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(video.read_bytes())
        return job

    def stages(self, speech_batch_ms: int = 4000, text_batch: int = 4) -> list[AnalysisStage]:
        audio = AudioExtractor(find_required_program("ffmpeg"), self.files, self._probe(), 30, 0)
        return [
            # On purpose not in the order in which they have to run.
            VisualVectorStage(self.vectors, pictures_per_batch=4),
            OnScreenTextStage(self.text, pictures_per_batch=text_batch),
            SpeechStage(self.speech, audio, batch_ms=speech_batch_ms),
        ]

    def attempt(self, stages: list[AnalysisStage] | None = None, max_attempts: int = 3) -> None:
        used_stages = self.stages() if stages is None else stages
        analysis = AnalysisStep(self.sessions, self.files, used_stages, self.results)
        worker = IndexJobWorker(self.sessions, self.pipeline(analysis), max_attempts, retry_delay_seconds=0)
        assert worker.run_once()

    def pipeline(self, analysis: AnalysisStep | None) -> IndexingPipeline:
        program = find_required_program("ffmpeg")
        evidence = EvidenceStep(
            *(self.sessions, self.files, FrameExtractor(program, 500, 1280), self._probe(), SelectionRule()),
            *(EvidenceLimits(min_free_disk_bytes=0), 60),
        )
        thumbnails = ThumbnailMaker(program, 20, 60)
        files = VideoFiles(self.storage)
        return IndexingPipeline(
            self.sessions, files, self._probe(), thumbnails, evidence, 10_000, 2000, analysis_step=analysis
        )

    def outcomes(self, job: IndexJob) -> list[AnalysisOutcome | None]:
        return [self.results.outcomes.get((job.id, kind)) for kind in AnalysisKind]

    @staticmethod
    def _probe() -> VideoProbe:
        return VideoProbe(find_required_program("ffprobe"), 30, 300)


@pytest.fixture
def service(sessions: sessionmaker[Session], tmp_path: Path) -> Service:
    return Service(sessions, tmp_path)


def fail_in_call(number: int, error: BaseException) -> Callable[[int], None]:
    def before_call(call_number: int) -> None:
        if call_number == number:
            raise error

    return before_call


def assert_complete(service: Service, job: IndexJob) -> None:
    """Everything is there exactly once, with the time of the video."""
    assert stored(service.sessions, job).status == JobStatus.SUCCEEDED
    assert service.outcomes(job) == [AnalysisOutcome.COMPLETED] * 3
    spoken_at = [part.start_ms for part in service.results.evidence(job.id, SPEECH)]
    assert len(spoken_at) == SECONDS
    assert all(abs(heard - expected) <= 40 for heard, expected in zip(spoken_at, ALL_TIMES, strict=True)), spoken_at
    for kind in (TEXT, VECTORS):
        assert [item.time_ms for item in service.results.evidence(job.id, kind)] == ALL_TIMES


# --- The ordinary way ------------------------------------------------------------------------------


def test_every_kind_of_evidence_is_complete_and_has_the_time_of_the_video(service: Service, video: Path) -> None:
    job = service.add(video)

    service.attempt()

    assert_complete(service, job)
    batches = service.results.batches(job.id, SPEECH)
    assert [(batch.number, batch.start_ms, batch.end_ms) for batch in batches] == [
        (0, 0, 4000),
        (1, 4000, 8000),
        (2, 8000, 10_000),
    ]
    assert service.text.calls == service.vectors.calls == [ALL_TIMES[0:4], ALL_TIMES[4:8], ALL_TIMES[8:10]]


def test_the_analyses_run_one_after_the_other_and_the_job_says_which(service: Service, video: Path) -> None:
    job = service.add(video)
    seen: list[str] = []

    def note_step(_: int) -> None:
        seen.append(stored(service.sessions, job).current_step)

    service.speech = FakeSpeechRecognizer(before_call=note_step)
    service.text = FakeTextDetector(before_call=note_step)
    service.vectors = FakeImageEncoder(before_call=note_step)
    service.attempt()

    assert seen == [SPEECH] * 3 + [TEXT] * 3 + [VECTORS] * 3


def test_the_results_say_where_they_come_from(service: Service, video: Path) -> None:
    job = service.add(video)

    service.attempt()

    provenances = {kind: service.results.batches(job.id, kind)[0].provenance for kind in AnalysisKind}
    assert [provenance.model.name for provenance in provenances.values()] == [
        "fake-speech",
        "fake-text",
        "fake-vectors",
    ]
    assert all(provenance.model.is_simulated for provenance in provenances.values())
    assert provenances[SPEECH].method == "v1 batch=4000"
    assert provenances[TEXT].source == provenances[VECTORS].source != provenances[SPEECH].source


# --- Videos without something ----------------------------------------------------------------------


def test_a_video_without_sound_is_no_failure(service: Service, silent_video: Path) -> None:
    job = service.add(silent_video)

    service.attempt()

    assert stored(service.sessions, job).status == JobStatus.SUCCEEDED
    assert service.outcomes(job) == [
        AnalysisOutcome.NOTHING_TO_ANALYSE,
        AnalysisOutcome.COMPLETED,
        AnalysisOutcome.COMPLETED,
    ]
    assert service.speech.clips == []


def test_a_video_in_which_nobody_speaks_is_analysed_with_no_result(
    service: Service, silent_video: Path, tmp_path: Path
) -> None:
    quiet = tmp_path / "quiet.mp4"
    silence = f"anullsrc=r=44100:d={SECONDS}"
    ffmpeg("-i", silent_video, "-f", "lavfi", "-i", silence, "-c:v", "copy", "-c:a", "aac", quiet)
    job = service.add(quiet)

    service.attempt()

    assert service.outcomes(job)[0] == AnalysisOutcome.COMPLETED
    assert service.results.evidence(job.id, SPEECH) == []
    assert len(service.speech.clips) == 3, "the model was asked"


def test_a_missing_model_is_not_an_empty_result(service: Service, video: Path) -> None:
    job = service.add(video)
    only_text = [stage for stage in service.stages() if stage.kind == TEXT]

    service.attempt(only_text)

    assert service.outcomes(job) == [
        AnalysisOutcome.NOT_AVAILABLE,
        AnalysisOutcome.COMPLETED,
        AnalysisOutcome.NOT_AVAILABLE,
    ]


def test_without_any_model_the_job_succeeds_as_before_and_the_log_says_so(
    service: Service, video: Path, caplog: pytest.LogCaptureFixture
) -> None:
    job = service.add(video)

    with caplog.at_level("INFO"):
        IndexJobWorker(service.sessions, service.pipeline(analysis=None)).run_once()

    assert stored(service.sessions, job).status == JobStatus.SUCCEEDED
    assert "no model is configured" in caplog.text


# --- Failures, and going on afterwards -------------------------------------------------------------


@pytest.mark.parametrize("kind", list(AnalysisKind))
def test_after_a_temporary_failure_only_the_missing_batches_are_done(
    service: Service, video: Path, kind: AnalysisKind
) -> None:
    job = service.add(video)
    fails_once = fail_in_call(2, TemporaryProcessingError("made up"))
    make = {SPEECH: FakeSpeechRecognizer, TEXT: FakeTextDetector, VECTORS: FakeImageEncoder}[kind]
    setattr(service, ATTRIBUTES[kind], make(before_call=fails_once))

    service.attempt()
    waiting = stored(service.sessions, job)
    assert (waiting.status, waiting.attempts) == (JobStatus.QUEUED, 1)
    assert len(service.results.batches(job.id, kind)) == 1

    service.attempt()
    assert_complete(service, job)
    assert calls(service) == {other: 4 if other == kind else 3 for other in AnalysisKind}, (
        "only the failed batch is repeated"
    )

    interrupted = {each: service.results.batches(job.id, each) for each in AnalysisKind}
    service.results = InMemoryAnalysisResults()
    run_with(service, job, video, service.stages())
    in_one_go = {each: service.results.batches(job.id, each) for each in AnalysisKind}
    assert interrupted == in_one_go, "the same numbers, times, evidence and origin as without a failure"


def test_a_shutdown_between_two_batches_keeps_what_is_done(service: Service, video: Path) -> None:
    job = service.add(video)
    stop_requested = Event()

    def stop_in_second_call(call_number: int) -> None:
        if call_number == 2:
            stop_requested.set()

    service.text = FakeTextDetector(before_call=stop_in_second_call)
    analysis = AnalysisStep(service.sessions, service.files, service.stages(), service.results)
    with service.sessions.begin() as session:
        running = IndexJobRepository(session).claim_next(datetime.now(UTC))
    with pytest.raises(ProcessingStoppedError):
        service.pipeline(analysis).process(running, stop_requested)
    assert len(service.results.batches(job.id, TEXT)) == 2, "the batch that was running is finished and saved"
    with service.sessions.begin() as session:
        IndexJobRepository(session).save_if_running(stored(service.sessions, job).give_back())

    service.attempt()

    assert_complete(service, job)
    assert stored(service.sessions, job).attempts == 1, "the shutdown did not count"
    assert len(service.text.calls) == 3


def test_a_permanent_failure_ends_the_job_and_leaves_the_finished_analyses(service: Service, video: Path) -> None:
    job = service.add(video)
    service.text = FakeTextDetector(before_call=fail_in_call(2, ProcessingError("made up")))

    service.attempt()

    failed = stored(service.sessions, job)
    assert (failed.status, failed.current_step, failed.error_message) == (JobStatus.FAILED, TEXT, "made up")
    assert service.outcomes(job) == [AnalysisOutcome.COMPLETED, None, None]
    assert len(service.results.evidence(job.id, SPEECH)) == SECONDS


class MixesUpTheClock(FakeSpeechRecognizer):
    def transcribe(self, clip: AudioClip) -> list[SpokenPart]:
        return [SpokenPart(clip.end_ms, clip.end_ms + 1, "[simulated speech]")]


class ForgetsOnePicture(FakeTextDetector):
    def read(self, pictures: list[Picture]) -> list[PictureText]:
        return super().read(pictures)[1:]


class ForgetsOneNumber(FakeImageEncoder):
    def encode(self, pictures: list[Picture]) -> list[PictureVector]:
        return [replace(vector, values=vector.values[1:]) for vector in super().encode(pictures)]


@pytest.mark.parametrize(
    ("kind", "attribute", "model"),
    [
        (SPEECH, "speech", MixesUpTheClock()),
        (TEXT, "text", ForgetsOnePicture()),
        (VECTORS, "vectors", ForgetsOneNumber()),
    ],
)
def test_an_invalid_answer_is_never_saved(
    service: Service, video: Path, kind: AnalysisKind, attribute: str, model: object
) -> None:
    job = service.add(video)
    setattr(service, attribute, model)

    service.attempt()

    failed = stored(service.sessions, job)
    assert (failed.status, failed.error_message) == (JobStatus.FAILED, INVALID_ANSWER)
    assert service.results.batches(job.id, kind) == []


def test_a_picture_that_cannot_be_read_is_a_temporary_problem(service: Service, video: Path) -> None:
    job = service.add(video)
    service.vectors = FakeImageEncoder(before_call=fail_in_call(1, OSError("disk")))

    service.attempt(max_attempts=1)

    assert stored(service.sessions, job).error_message == NOT_ANALYSED_NOW


def test_an_unknown_outcome_of_a_save_gives_no_result_twice(service: Service, video: Path) -> None:
    """The save succeeds, but the answer of the database is lost."""

    class LosesOneAnswer(InMemoryAnalysisResults):
        has_failed = False

        def save_batch(self, job_id: UUID, kind: AnalysisKind, batch: AnalysedBatch) -> None:
            super().save_batch(job_id, kind, batch)
            if kind == TEXT and not self.has_failed:
                self.has_failed = True
                raise connection_lost()

    job = service.add(video)
    service.results = LosesOneAnswer()

    service.attempt()
    assert stored(service.sessions, job).status == JobStatus.QUEUED

    service.attempt()
    assert_complete(service, job)
    assert len(service.text.calls) == 3


def test_a_save_that_failed_is_done_again(service: Service, video: Path) -> None:
    class RefusesOnce(InMemoryAnalysisResults):
        has_failed = False

        def save_batch(self, job_id: UUID, kind: AnalysisKind, batch: AnalysedBatch) -> None:
            if kind == VECTORS and batch.number == 1 and not self.has_failed:
                self.has_failed = True
                raise connection_lost()
            super().save_batch(job_id, kind, batch)

    job = service.add(video)
    service.results = RefusesOnce()

    service.attempt(max_attempts=2)
    service.attempt(max_attempts=2)

    assert_complete(service, job)


def connection_lost() -> Exception:
    return OperationalError("made up", {}, Exception(NOT_SAVED))


class SoundWithMissingSeconds:
    """Stands in for AudioExtractor. The missing seconds are listed for each start of a batch."""

    def __init__(self, missing: dict[int, tuple[int, ...]], has_sound: bool = False) -> None:
        self._missing = missing
        self._has_sound = has_sound

    @contextmanager
    def extract(
        self, job_id: UUID, video: Path, facts: VideoFacts, start_ms: int, end_ms: int, stop_requested: Event
    ) -> Iterator[ExtractedSound]:
        clip = AudioClip(video, start_ms, end_ms)
        yield ExtractedSound(clip, self._has_sound, missing_seconds=self._missing.get(start_ms, ()))


def test_missing_seconds_are_saved_with_the_batch(service: Service, video: Path) -> None:
    job = service.add(video)

    service.attempt([SpeechStage(service.speech, SoundWithMissingSeconds({4000: (5, 6)}), batch_ms=4000)])

    assert [batch.missing_seconds for batch in service.results.batches(job.id, SPEECH)] == [(), (5, 6), ()]
    assert service.outcomes(job)[0] == AnalysisOutcome.COMPLETED


def test_a_long_gap_is_noticed_across_two_batches_and_two_attempts(service: Service, video: Path) -> None:
    """Three missing seconds are acceptable in each batch, and six in a row are not."""
    job = service.add(video)
    sound = SoundWithMissingSeconds({0: (1, 2, 3), 4000: (4, 5, 6)})

    class StopsAfterTheFirstBatch(InMemoryAnalysisResults):
        has_failed = False

        def save_batch(self, job_id: UUID, kind: AnalysisKind, batch: AnalysedBatch) -> None:
            super().save_batch(job_id, kind, batch)
            if not self.has_failed:
                self.has_failed = True
                raise connection_lost()

    service.results = StopsAfterTheFirstBatch()
    stages = [SpeechStage(service.speech, sound, batch_ms=4000)]
    service.attempt(stages)
    assert stored(service.sessions, job).status == JobStatus.QUEUED

    service.attempt(stages)

    failed = stored(service.sessions, job)
    assert (failed.status, failed.error_message) == (JobStatus.FAILED, TOO_MUCH_MISSING)
    assert len(service.results.batches(job.id, SPEECH)) == 1


# --- When finished results are no longer valid -----------------------------------------------------


def stop_before_the_vectors(service: Service, video: Path) -> IndexJob:
    """Speech and text are complete, and the job waits for its next attempt."""
    job = service.add(video)
    service.vectors = FakeImageEncoder(before_call=fail_in_call(1, TemporaryProcessingError("made up")))
    service.attempt()
    assert service.outcomes(job) == [AnalysisOutcome.COMPLETED, AnalysisOutcome.COMPLETED, None]
    return job


def run_with(service: Service, job: IndexJob, video: Path, stages: list[AnalysisStage]) -> None:
    """Analyses a job once more, without the worker, which would not take a finished job again."""
    facts = VideoProbe(find_required_program("ffprobe"), 30, 300).read(video, Event())
    AnalysisStep(service.sessions, service.files, stages, service.results).run(
        stored(service.sessions, job), video, facts, Event()
    )


def calls(service: Service) -> dict[AnalysisKind, int]:
    return {SPEECH: len(service.speech.clips), TEXT: len(service.text.calls), VECTORS: len(service.vectors.calls)}


@pytest.mark.parametrize("kind", list(AnalysisKind))
@pytest.mark.parametrize("change", [{"name": "other"}, {"version": "2"}, {"settings": "language=he"}])
def test_a_changed_model_repeats_only_its_own_analysis(
    service: Service, video: Path, kind: AnalysisKind, change: dict[str, str]
) -> None:
    job = service.add(video)
    service.attempt()
    before = {other: service.results.batches(job.id, other) for other in AnalysisKind}
    model = getattr(service, ATTRIBUTES[kind])
    model.identity = replace(model.identity, **change)

    run_with(service, job, video, service.stages())

    assert_complete(service, job)
    assert calls(service) == {other: 6 if other == kind else 3 for other in AnalysisKind}
    for other in AnalysisKind:
        after = service.results.batches(job.id, other)
        if other == kind:
            assert {batch.provenance.model for batch in after} == {model.identity}
        else:
            assert after == before[other]


def test_without_a_change_nothing_is_repeated(service: Service, video: Path) -> None:
    job = service.add(video)
    service.attempt()

    run_with(service, job, video, service.stages())

    assert_complete(service, job)
    assert calls(service) == {SPEECH: 3, TEXT: 3, VECTORS: 3}


def test_another_batch_size_repeats_only_its_own_analysis(service: Service, video: Path) -> None:
    job = service.add(video)
    service.attempt()
    speech_in_other_batches, text_in_other_batches = service.stages(speech_batch_ms=5000), service.stages(text_batch=5)

    run_with(service, job, video, speech_in_other_batches)
    assert calls(service) == {SPEECH: 5, TEXT: 3, VECTORS: 3}
    run_with(service, job, video, [speech_in_other_batches[2], text_in_other_batches[1], speech_in_other_batches[0]])
    assert calls(service) == {SPEECH: 5, TEXT: 5, VECTORS: 3}
    assert_complete(service, job)


@pytest.mark.parametrize("kind", list(AnalysisKind))
def test_a_model_that_changes_in_the_middle_leaves_nothing_of_the_old_one(
    service: Service, video: Path, kind: AnalysisKind
) -> None:
    job = service.add(video)
    make = {SPEECH: FakeSpeechRecognizer, TEXT: FakeTextDetector, VECTORS: FakeImageEncoder}[kind]
    setattr(service, ATTRIBUTES[kind], make(before_call=fail_in_call(3, TemporaryProcessingError("made up"))))
    service.attempt()
    assert len(service.results.batches(job.id, kind)) == 2

    setattr(service, ATTRIBUTES[kind], make(version="2"))
    service.attempt()

    assert_complete(service, job)
    assert {batch.provenance.model.version for batch in service.results.batches(job.id, kind)} == {"2"}


def test_other_pictures_repeat_the_text_and_not_the_speech(
    service: Service, video: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    job = stop_before_the_vectors(service, video)
    # Another quality gives pictures of the same times with other content.
    monkeypatch.setattr("app.indexing.frame_extractor.JPEG_QUALITY", 20)

    service.attempt()

    assert_complete(service, job)
    assert (len(service.text.calls), len(service.speech.clips)) == (6, 3)


def test_pictures_of_another_ffmpeg_repeat_the_text(
    service: Service, video: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """The settings are the same, and only the files are different."""
    job = stop_before_the_vectors(service, video)
    same_description = FrameExtractor("ffmpeg", 500, 1280).description
    monkeypatch.setattr(FrameExtractor, "description", same_description)
    monkeypatch.setattr("app.indexing.frame_extractor.JPEG_QUALITY", 20)
    service.files.path(job.id, 3000).unlink()

    service.attempt()

    assert_complete(service, job)
    assert len(service.text.calls) == 6


def test_vectors_of_another_size_begin_anew(service: Service, video: Path) -> None:
    job = service.add(video)
    service.vectors = FakeImageEncoder(dimensions=8, before_call=fail_in_call(2, TemporaryProcessingError("made up")))
    service.attempt()
    service.vectors = FakeImageEncoder(dimensions=4)

    service.attempt()

    assert_complete(service, job)
    assert {len(vector.values) for vector in service.results.evidence(job.id, VECTORS)} == {4}


def test_the_same_pictures_collected_again_keep_their_text(service: Service, video: Path) -> None:
    job = stop_before_the_vectors(service, video)
    # A file is lost, so the visual evidence begins anew, with the same settings.
    service.files.path(job.id, 3000).unlink()

    service.attempt()

    assert_complete(service, job)
    assert len(service.text.calls) == 3


def test_the_fake_storage_refuses_a_batch_of_another_origin(service: Service, video: Path) -> None:
    """Step 2.12 has to keep this rule too."""
    job = service.add(video)
    service.attempt()
    batch = service.results.batches(job.id, TEXT)[0]
    other_model = replace(batch.provenance.model, version="9")

    with pytest.raises(ValueError, match="another way"):
        service.results.save_batch(
            job.id, TEXT, replace(batch, provenance=replace(batch.provenance, model=other_model))
        )


# --- Long videos -----------------------------------------------------------------------------------

HOUR_MS = 3_600_000


def count_results_in_memory() -> int:
    """All results that exist anywhere in this process, whoever holds them."""
    kinds = (AnalysedBatch, SpokenPart, PictureText, PictureVector)
    return sum(isinstance(thing, kinds) for thing in gc.get_objects())


class ForgettingResults:
    """Keeps nothing. So a result that still exists later is held by the code under test."""

    def __init__(self) -> None:
        self.batch_counts = {kind: 0 for kind in AnalysisKind}
        self.most_results = 0

    def begin(self, job_id: UUID, kind: AnalysisKind, provenance: Provenance) -> SavedProgress:
        return SavedProgress()

    def save_batch(self, job_id: UUID, kind: AnalysisKind, batch: AnalysedBatch) -> None:
        self.batch_counts[kind] += 1
        # Going through the whole memory is slow, so not for every batch.
        if self.batch_counts[kind] % 48 == 0:
            self.most_results = max(self.most_results, count_results_in_memory())

    def finish(self, job_id: UUID, kind: AnalysisKind, outcome: AnalysisOutcome) -> None:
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


def add_pictures(service: Service, hours: int) -> IndexJob:
    """A picture every two seconds, as in a film."""
    job = add_job(service.sessions)
    times_ms = range(0, hours * HOUR_MS, 2000)
    evidence = [VisualEvidence(time_ms, time_ms + 2000, 64, 48, 1000) for time_ms in times_ms]
    with service.sessions.begin() as session:
        VisualEvidenceRepository(session).add(job.id, evidence)
    return job


def test_twelve_hours_are_analysed_with_one_batch_in_memory(service: Service, tmp_path: Path) -> None:
    hours = 12
    job = add_pictures(service, hours)
    picture = tmp_path / "picture"
    picture.write_bytes(b"picture")
    facts = VideoFacts(
        *(0, hours * HOUR_MS, 0, (0, 1), 64, 48, 0, None, None, None, None),
        audio_tracks=(AudioTrack(None, None, None),),
        subtitle_tracks=(),
    )
    results = ForgettingResults()
    stages = [
        SpeechStage(LongSpeech(), SoundWithMissingSeconds({}, has_sound=True)),
        OnScreenTextStage(LongText()),
        VisualVectorStage(LongVectors(picture)),
    ]

    results_before = count_results_in_memory()
    tracemalloc.start()
    try:
        AnalysisStep(service.sessions, service.files, stages, results).run(job, picture, facts, Event())
        peak_bytes = tracemalloc.get_traced_memory()[1]
    finally:
        tracemalloc.stop()

    assert results.batch_counts == {SPEECH: 144, TEXT: 1350, VECTORS: 1350}
    # One batch has at most twenty results. The rest is what a model answered just before.
    assert results.most_results - results_before <= 60
    # Mostly the list of the 21,600 pictures. All vectors together would need more than 500 MB.
    assert peak_bytes < 60_000_000, peak_bytes
