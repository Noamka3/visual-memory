"""The whole way of a video through the analysis: real database, worker, ffmpeg and files, simulated models.

What happens when the process is killed is shown in test_crashes.py.
"""

import hashlib
import os
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import replace
from datetime import UTC, datetime
from pathlib import Path
from threading import Event
from typing import Any
from uuid import UUID, uuid4

import pytest
from sqlalchemy import select, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import ActiveIndexRow, JobIndexRow, SegmentRow
from app.decoding.decoder import Decoder
from app.indexing.analysis_results import (
    EVIDENCE_KINDS,
    TEXT_VECTOR_KINDS,
    AnalysedBatch,
    AnalysisKind,
    AnalysisOutcome,
)
from app.indexing.analysis_stages import AnalysisStage, OnScreenTextStage, SpeechStage, VisualVectorStage
from app.indexing.analysis_step import NOT_ANALYSED_NOW, TOO_MUCH_MISSING, AnalysisStep
from app.indexing.audio_extractor import AudioExtractor, ExtractedSound
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.evidence_step import EvidenceLimits, EvidenceStep
from app.indexing.frame_extractor import FrameExtractor
from app.indexing.frame_selection import SelectionRule
from app.indexing.index_step import IndexStep
from app.indexing.pipeline import NO_MEMORY, NOT_SAVED, IndexingPipeline
from app.indexing.search_index import IndexOutcome, SegmentSettings
from app.indexing.text_vector_step import TextVectorStep
from app.indexing.thumbnail_maker import ThumbnailMaker
from app.indexing.video_facts import VideoFacts
from app.indexing.video_files import VideoFiles
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.jobs.index_job import DEFAULT_ATTEMPT_LIMITS, AttemptLimits, IndexJob, JobStatus
from app.jobs.worker import UNEXPECTED_FAILURE, IndexJobWorker
from app.ml.answer_checks import INVALID_ANSWER
from app.ml.contracts import AudioClip, Picture, PictureText, PictureVector, SpokenPart
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.visual_evidence_repository import VisualEvidenceRepository
from tests.decoders import a_decoder
from tests.fakes.models import FakeImageEncoder, FakeSpeechRecognizer, FakeTextDetector, FakeTextEncoder
from tests.indexing.media import ffmpeg
from tests.indexing.pictures import make_video_of, slide
from tests.integration.stored_results import StoredResults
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

    def __init__(self, sessions: sessionmaker[Session], tmp_path: Path, decoder: Decoder | None = None) -> None:
        self.sessions = sessions
        self._decoder = decoder or a_decoder()
        self.storage = tmp_path / "storage"
        self.files = EvidenceFiles(tmp_path / "evidence")
        self.results = StoredResults(sessions)
        self.speech = FakeSpeechRecognizer()
        self.text = FakeTextDetector()
        self.vectors = FakeImageEncoder()
        self.text_vectors: FakeTextEncoder | None = FakeTextEncoder()
        self.texts_per_batch = 1
        self.segment_settings = SegmentSettings(length_ms=4000, overlap_ms=1000)

    def add(self, video: Path, video_id: UUID | None = None) -> IndexJob:
        job = add_job(self.sessions, video_id=video_id)
        file = self.storage / job.storage_key
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_bytes(video.read_bytes())
        return job

    def stages(self, speech_batch_ms: int = 4000, text_batch: int = 4) -> list[AnalysisStage]:
        audio = AudioExtractor(self._decoder, self.files, self._probe(), 30, 0)
        return [
            # On purpose not in the order in which they have to run.
            VisualVectorStage(self.vectors, pictures_per_batch=4),
            OnScreenTextStage(self.text, pictures_per_batch=text_batch),
            SpeechStage(self.speech, audio, batch_ms=speech_batch_ms),
        ]

    def attempt(
        self, stages: list[AnalysisStage] | None = None, limits: AttemptLimits = DEFAULT_ATTEMPT_LIMITS
    ) -> None:
        worker = IndexJobWorker(self.sessions, self.pipeline(self.analysis(stages)), limits, retry_delay_seconds=0)
        assert worker.run_once()

    def analysis(self, stages: list[AnalysisStage] | None = None) -> AnalysisStep:
        used_stages = self.stages() if stages is None else stages
        return AnalysisStep(EVIDENCE_KINDS, used_stages, self.results, allow_simulated_models=True)

    def pipeline(self, analysis: AnalysisStep) -> IndexingPipeline:
        evidence = EvidenceStep(
            *(self.sessions, self.files, FrameExtractor(self._decoder, 500, 1280), self._probe(), SelectionRule()),
            *(EvidenceLimits(min_free_disk_bytes=0), 60),
        )
        thumbnails = ThumbnailMaker(self._decoder, 20, 60)
        files = VideoFiles(self.storage)
        text_vectors = TextVectorStep(
            *(self.sessions, self.results, self.segment_settings, self.text_vectors),
            allow_simulated_models=True,
            texts_per_batch=self.texts_per_batch,
        )
        index = IndexStep(self.sessions, self.segment_settings)
        return IndexingPipeline(
            self.sessions, files, self._probe(), thumbnails, evidence, analysis, text_vectors, index
        )

    def pretend_that_the_models_are_real(self) -> None:
        """An index of simulated results is never published. Only for the throwaway database of a test."""
        for model in (self.speech, self.text, self.vectors, self.text_vectors):
            model.identity = replace(model.identity, is_simulated=False)

    def index_outcome(self, job: IndexJob) -> str | None:
        with self.sessions() as session:
            return session.scalar(select(JobIndexRow.outcome).where(JobIndexRow.job_id == job.id))

    def segments(self, job: IndexJob) -> list[tuple]:
        """The content of the job's index, without the numbers that the database gives."""
        of_the_job = select(JobIndexRow.index_id).where(JobIndexRow.job_id == job.id).scalar_subquery()
        segments = select(SegmentRow).where(SegmentRow.index_id == of_the_job).order_by(SegmentRow.start_ms)
        with self.sessions() as session:
            return [
                (
                    *(row.start_ms, row.end_ms, row.transcript, row.ocr_text, row.ocr_lines),
                    *map(as_tuple, (row.visual_embedding, row.transcript_embedding, row.ocr_embedding)),
                )
                for row in session.scalars(segments)
            ]

    def active_index(self, job: IndexJob) -> tuple[int, UUID] | None:
        with self.sessions() as session:
            row = session.get(ActiveIndexRow, job.video_id)
            return None if row is None else (row.index_id, row.job_id)

    def outcomes(self, job: IndexJob) -> list[AnalysisOutcome | None]:
        return [self.results.outcome(job.id, kind) for kind in EVIDENCE_KINDS]

    @staticmethod
    def _probe() -> VideoProbe:
        return VideoProbe(a_decoder(), 30, 300)


def as_tuple(vector: Any | None) -> tuple[float, ...] | None:
    return None if vector is None else tuple(vector)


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
    assert stored(service.sessions, job).attempts_without_progress == 0, "also after the end of the job is saved"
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

    runs = {kind: service.results.run(job.id, kind) for kind in EVIDENCE_KINDS}
    assert [run.model_name for run in runs.values()] == ["fake-speech", "fake-text", "fake-vectors"]
    assert all(run.is_simulated and run.video_id == job.video_id for run in runs.values())
    assert [run.method for run in runs.values()] == [
        f"v1 batch=4000 decoder={a_decoder().identity}",
        *["v2 batch=4", "v2 batch=4"],
    ]
    assert [run.dimensions for run in runs.values()] == [None, None, 8]
    sha256 = hashlib.sha256(video.read_bytes()).hexdigest()
    assert runs[SPEECH].source == f"video={sha256} stream=1 start=0 end=10000"
    assert runs[TEXT].source == runs[VECTORS].source
    assert stored(service.sessions, job).video_sha256 == sha256


def test_the_segments_have_what_was_said_and_shown_in_their_time(service: Service, video: Path) -> None:
    """The tones are at the beginning of every second, and every second has a slide of its own."""
    service.pretend_that_the_models_are_real()
    job = service.add(video)

    service.attempt()

    segments = service.segments(job)
    assert [(start_ms, end_ms) for start_ms, end_ms, *_ in segments] == [(0, 4000), (3000, 7000), (6000, 10_000)]
    for start_ms, end_ms, transcript, written, *_ in segments:
        assert transcript == " ".join(["[simulated speech]"] * 4)
        assert written.splitlines() == [f"[simulated text at {time_ms}]" for time_ms in range(start_ms, end_ms, 1000)]
    assert service.index_outcome(job) == IndexOutcome.PUBLISHED
    assert service.active_index(job)[1] == job.id


def test_simulated_results_are_indexed_and_never_become_active(service: Service, video: Path) -> None:
    job = service.add(video)

    service.attempt()

    assert len(service.segments(job)) == 3
    assert (service.index_outcome(job), service.active_index(job)) == (IndexOutcome.SIMULATED, None)


def test_the_words_of_the_video_get_vectors(service: Service, video: Path) -> None:
    job = service.add(video)

    service.attempt()

    assert [service.results.outcome(job.id, kind) for kind in TEXT_VECTOR_KINDS] == [AnalysisOutcome.COMPLETED] * 2
    # Every segment has the same four tones, and other pictures. One text in each batch.
    assert [len(texts) for texts in service.text_vectors.calls] == [1, 1, 1, 1]
    with service.sessions() as session:
        vectors = session.execute(select(SegmentRow.transcript_embedding, SegmentRow.ocr_embedding)).all()
    assert len(vectors) == 3
    assert all(vector is not None for pair in vectors for vector in pair)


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


@pytest.mark.parametrize(
    ("missing", "expected"),
    [
        pytest.param("text model", [AnalysisOutcome.NOT_AVAILABLE] * 2, id="no text model"),
        pytest.param(
            "speech model", [AnalysisOutcome.NOT_AVAILABLE, AnalysisOutcome.COMPLETED], id="nobody knows what was said"
        ),
        pytest.param("sound", [AnalysisOutcome.NOTHING_TO_ANALYSE, AnalysisOutcome.COMPLETED], id="nothing was said"),
    ],
)
def test_no_words_and_no_model_are_told_apart(
    service: Service, video: Path, silent_video: Path, missing: str, expected: list[AnalysisOutcome]
) -> None:
    job = service.add(silent_video if missing == "sound" else video)
    if missing == "text model":
        service.text_vectors = None

    service.attempt([stage for stage in service.stages() if missing != "speech model" or stage.kind != SPEECH])

    assert stored(service.sessions, job).status == JobStatus.SUCCEEDED
    assert [service.results.outcome(job.id, kind) for kind in TEXT_VECTOR_KINDS] == expected


def test_without_any_model_the_job_succeeds_and_every_analysis_is_noted_as_missing(
    service: Service, video: Path
) -> None:
    job = service.add(video)

    service.attempt(stages=[])

    assert stored(service.sessions, job).status == JobStatus.SUCCEEDED
    assert service.outcomes(job) == [AnalysisOutcome.NOT_AVAILABLE] * 3


def test_the_service_refuses_simulated_models(service: Service, video: Path) -> None:
    job = service.add(video)
    as_in_the_service = AnalysisStep(EVIDENCE_KINDS, service.stages(), service.results)

    IndexJobWorker(service.sessions, service.pipeline(as_in_the_service)).run_once()

    assert stored(service.sessions, job).status == JobStatus.FAILED
    assert all(service.results.runs_of_video(job.video_id, kind) == [] for kind in EVIDENCE_KINDS)
    assert calls(service) == {SPEECH: 0, TEXT: 0, VECTORS: 0}


# --- Failures, and going on afterwards -------------------------------------------------------------


@pytest.mark.parametrize("kind", EVIDENCE_KINDS)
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
    assert service.results.batches_done(job.id, kind) == 1

    service.attempt()
    assert_complete(service, job)
    assert calls(service) == {other: 4 if other == kind else 3 for other in EVIDENCE_KINDS}, (
        "only the failed batch is repeated"
    )

    interrupted = {each: service.results.evidence(job.id, each) for each in EVIDENCE_KINDS}
    another_video = service.add(video)
    service.attempt()
    in_one_go = {each: service.results.evidence(another_video.id, each) for each in EVIDENCE_KINDS}
    assert interrupted == in_one_go, "the same evidence as without a failure"


def test_a_shutdown_between_two_batches_keeps_what_is_done(service: Service, video: Path) -> None:
    job = service.add(video)
    stop_requested = Event()

    def stop_in_second_call(call_number: int) -> None:
        if call_number == 2:
            stop_requested.set()

    service.text = FakeTextDetector(before_call=stop_in_second_call)
    analysis = service.analysis()
    with service.sessions.begin() as session:
        running = IndexJobRepository(session).claim_next(datetime.now(UTC))
    with pytest.raises(ProcessingStoppedError):
        service.pipeline(analysis).process(running, stop_requested)
    assert service.results.batches_done(job.id, TEXT) == 2, "the batch that was running is finished and saved"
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


def no_memory(_: int) -> None:
    raise MemoryError


@pytest.mark.parametrize("attribute", ["speech", "text", "vectors", "text_vectors"])
def test_a_full_memory_is_tried_again_and_the_work_goes_on(service: Service, video: Path, attribute: str) -> None:
    job = service.add(video)
    model = getattr(service, attribute)
    model._before_call = fail_in_call(2, MemoryError())

    service.attempt()
    assert (stored(service.sessions, job).status, stored(service.sessions, job).attempts) == (JobStatus.QUEUED, 1)

    service.attempt()
    assert_complete(service, job)


@pytest.mark.parametrize("place", ["text_vector_step", "index_step"])
def test_a_full_memory_outside_of_a_model_is_temporary_too(
    service: Service, video: Path, monkeypatch: pytest.MonkeyPatch, place: str
) -> None:
    job = service.add(video)

    with monkeypatch.context() as patch:
        patch.setattr(f"app.indexing.{place}.read_segments", lambda *_: no_memory(1))
        service.attempt()
    assert stored(service.sessions, job).status == JobStatus.QUEUED

    service.attempt()
    assert_complete(service, job)


def test_a_memory_that_stays_full_ends_the_job_after_three_attempts(service: Service, video: Path) -> None:
    job = service.add(video)
    service.speech = FakeSpeechRecognizer(before_call=no_memory)

    for _ in range(3):
        service.attempt()

    failed = stored(service.sessions, job)
    assert (failed.status, failed.attempts, failed.error_message) == (JobStatus.FAILED, 3, NO_MEMORY)


def test_a_memory_that_fills_again_and_again_ends_the_job_although_it_makes_progress(
    service: Service, video: Path
) -> None:
    """Every attempt saves one batch, so only the limit of all attempts can end the job."""
    job = service.add(video)
    limits = AttemptLimits(without_progress=3, total=4)

    for _ in range(4):
        service.speech = FakeSpeechRecognizer(before_call=fail_in_call(2, MemoryError()))
        service.text = FakeTextDetector(before_call=fail_in_call(2, MemoryError()))
        service.attempt(limits=limits)

    assert (stored(service.sessions, job).status, stored(service.sessions, job).attempts) == (JobStatus.FAILED, 4)


def test_failed_vectors_of_text_leave_the_active_index_and_the_finished_analyses(service: Service, video: Path) -> None:
    service.pretend_that_the_models_are_real()
    first = service.add(video)
    service.attempt()
    before = service.active_index(first)
    second = service.add(video, first.video_id)
    service.text_vectors = FakeTextEncoder(version="2")
    service.text_vectors.vector_of = lambda text: (0.0,) * 8
    service.pretend_that_the_models_are_real()

    service.attempt()

    failed = stored(service.sessions, second)
    assert (failed.status, failed.error_message) == (JobStatus.FAILED, INVALID_ANSWER)
    assert failed.current_step == "speech vectors"
    assert service.outcomes(second) == [AnalysisOutcome.COMPLETED] * 3
    assert service.active_index(first) == before


def fail_to_publish(
    monkeypatch: pytest.MonkeyPatch, bad: IndexJob, fail: Callable[[Session], None], *, always: bool
) -> None:
    """After the index of the bad job has become the active one, in the same transaction."""
    original = IndexStep.publish
    failures = []

    def publish(step: IndexStep, session: Session, job: IndexJob) -> None:
        original(step, session, job)
        if job.id == bad.id and (always or not failures):
            failures.append(job.id)
            fail(session)

    monkeypatch.setattr(IndexStep, "publish", publish)


def fill_the_memory(_: Session) -> None:
    raise MemoryError


def take_too_long(session: Session) -> None:
    session.execute(text("SET LOCAL statement_timeout = 20"))
    session.execute(text("SELECT pg_sleep(5)"))


def lose_the_connection(session: Session) -> None:
    session.execute(text("SELECT pg_terminate_backend(pg_backend_pid())"))


TEMPORARY_FAILURES = [
    pytest.param(fill_the_memory, NO_MEMORY, id="full memory"),
    pytest.param(take_too_long, NOT_SAVED, id="query that takes too long"),
    pytest.param(lose_the_connection, NOT_SAVED, id="lost connection"),
]


@pytest.fixture
def replacing(service: Service, video: Path) -> tuple[IndexJob, IndexJob]:
    """A video with an active index, and a waiting job that would replace it with another one."""
    service.pretend_that_the_models_are_real()
    first = service.add(video)
    service.attempt()
    service.segment_settings = SegmentSettings(5000, 0)
    return first, service.add(video, first.video_id)


@pytest.mark.parametrize(("fail", "_reason"), TEMPORARY_FAILURES)
def test_an_index_that_could_not_be_published_is_published_by_the_next_attempt(
    service: Service,
    replacing: tuple[IndexJob, IndexJob],
    monkeypatch: pytest.MonkeyPatch,
    fail: Callable[[Session], None],
    _reason: str,
) -> None:
    first, second = replacing
    before = service.active_index(first)
    fail_to_publish(monkeypatch, second, fail, always=False)
    worker = IndexJobWorker(service.sessions, service.pipeline(service.analysis()), retry_delay_seconds=0)

    worker.run_once()
    assert service.active_index(first) == before
    assert service.index_outcome(second) is None
    analysed = calls(service)

    while worker.run_once():
        pass

    assert (stored(service.sessions, second).status, stored(service.sessions, second).attempts) == (
        JobStatus.SUCCEEDED,
        2,
    )
    assert service.active_index(first)[1] == second.id
    assert calls(service) == analysed, "no model was asked again"


@pytest.mark.parametrize(("fail", "reason"), TEMPORARY_FAILURES)
def test_an_index_that_can_never_be_published_ends_its_job_and_leaves_the_active_one(
    service: Service,
    replacing: tuple[IndexJob, IndexJob],
    video: Path,
    monkeypatch: pytest.MonkeyPatch,
    fail: Callable[[Session], None],
    reason: str,
) -> None:
    first, second = replacing
    before = service.active_index(first)
    fail_to_publish(monkeypatch, second, fail, always=True)
    later = service.add(video)
    worker = IndexJobWorker(service.sessions, service.pipeline(service.analysis()), retry_delay_seconds=0)

    for _ in range(10):
        worker.run_once()

    failed = stored(service.sessions, second)
    # The first attempt made progress with the vectors of the new segments, and the three after it none.
    assert (failed.status, failed.error_message, failed.attempts) == (JobStatus.FAILED, reason, 4)
    assert service.active_index(first) == before
    assert service.active_index(later)[1] == later.id, "the next job is not held up"


def test_a_defect_while_publishing_fails_the_job_at_once_and_leaves_the_active_index(
    service: Service,
    replacing: tuple[IndexJob, IndexJob],
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    first, second = replacing
    before = service.active_index(first)
    words = "PRIVATE TEXT"
    fail_to_publish(monkeypatch, second, lambda _: quote_the_text(words), always=True)

    service.attempt()

    failed = stored(service.sessions, second)
    assert (failed.status, failed.error_message, failed.attempts) == (JobStatus.FAILED, UNEXPECTED_FAILURE, 1)
    assert (service.active_index(first), service.index_outcome(second)) == (before, None)
    assert "ended with an unexpected error: RuntimeError" in caplog.text
    assert words not in caplog.text


def test_the_log_says_what_caused_a_temporary_problem(
    service: Service, video: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    service.add(video)

    def lose_the_index(*_: object) -> None:
        raise connection_lost()

    monkeypatch.setattr(IndexStep, "build", lose_the_index)
    with caplog.at_level("INFO"):
        service.attempt()

    assert "ended early: TemporaryProcessingError, caused by OperationalError" in caplog.text


def test_neither_words_nor_vectors_reach_the_log_of_the_service(
    service: Service, video: Path, caplog: pytest.LogCaptureFixture
) -> None:
    """In a run that goes well, and in one that fails in the text model with an error that quotes its input."""
    with caplog.at_level("DEBUG"):
        service.add(video)
        service.attempt()
        encoder = service.text_vectors
        service.text_vectors = FakeTextEncoder(version="2")
        service.text_vectors.vector_of = quote_the_text
        service.add(video)
        service.attempt()

    words = {text for call in encoder.calls for text in call}
    numbers = {str(number) for text in words for number in encoder.vector_of(text)}
    assert "ended with an unexpected error: RuntimeError" in caplog.text
    leaks = [position for position, secret in enumerate(sorted(words | numbers)) if secret in caplog.text]
    assert leaks == []


def quote_the_text(text: str) -> None:
    raise RuntimeError(text)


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
    assert service.results.batches_done(job.id, kind) == 0
    assert service.results.evidence(job.id, kind) == []


def test_a_picture_that_cannot_be_read_is_a_temporary_problem(service: Service, video: Path) -> None:
    job = service.add(video)
    service.vectors = FakeImageEncoder(before_call=fail_in_call(1, OSError("disk")))

    service.attempt(limits=AttemptLimits(total=1))

    assert stored(service.sessions, job).error_message == NOT_ANALYSED_NOW


def test_an_unknown_outcome_of_a_save_gives_no_result_twice(service: Service, video: Path) -> None:
    """The save succeeds, but the answer of the database is lost."""

    class LosesOneAnswer(StoredResults):
        has_failed = False

        def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
            super().save_batch(job_id, run_id, batch)
            if batch.provenance.model.name == "fake-text" and not self.has_failed:
                self.has_failed = True
                raise connection_lost()

    job = service.add(video)
    service.results = LosesOneAnswer(service.sessions)

    service.attempt()
    assert stored(service.sessions, job).status == JobStatus.QUEUED

    service.attempt()
    assert_complete(service, job)
    assert len(service.text.calls) == 3


def test_a_save_that_failed_is_done_again(service: Service, video: Path) -> None:
    class RefusesOnce(StoredResults):
        has_failed = False

        def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
            if batch.provenance.dimensions is not None and batch.number == 1 and not self.has_failed:
                self.has_failed = True
                raise connection_lost()
            super().save_batch(job_id, run_id, batch)

    job = service.add(video)
    service.results = RefusesOnce(service.sessions)

    service.attempt()
    service.attempt()

    assert_complete(service, job)


def connection_lost() -> Exception:
    return OperationalError("made up", {}, Exception(NOT_SAVED))


class SoundWithMissingSeconds:
    """Stands in for AudioExtractor. The missing seconds are listed for each start of a batch."""

    decoder_identity = "a decoder"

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

    assert service.results.run(job.id, SPEECH).missing_seconds == [5, 6]
    assert service.outcomes(job)[0] == AnalysisOutcome.COMPLETED


def test_a_long_gap_is_noticed_across_two_batches_and_two_attempts(service: Service, video: Path) -> None:
    """Three missing seconds are acceptable in each batch, and six in a row are not."""
    job = service.add(video)
    sound = SoundWithMissingSeconds({0: (1, 2, 3), 4000: (4, 5, 6)})

    class StopsAfterTheFirstBatch(StoredResults):
        has_failed = False

        def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
            super().save_batch(job_id, run_id, batch)
            if not self.has_failed:
                self.has_failed = True
                raise connection_lost()

    service.results = StopsAfterTheFirstBatch(service.sessions)
    stages = [SpeechStage(service.speech, sound, batch_ms=4000)]
    service.attempt(stages)
    assert stored(service.sessions, job).status == JobStatus.QUEUED

    service.attempt(stages)

    failed = stored(service.sessions, job)
    assert (failed.status, failed.error_message) == (JobStatus.FAILED, TOO_MUCH_MISSING)
    assert service.results.batches_done(job.id, SPEECH) == 1


# --- When finished results are no longer valid -----------------------------------------------------


def stop_before_the_vectors(service: Service, video: Path) -> IndexJob:
    """Speech and text are complete, and the job waits for its next attempt."""
    job = service.add(video)
    service.vectors = FakeImageEncoder(before_call=fail_in_call(1, TemporaryProcessingError("made up")))
    service.attempt()
    assert service.outcomes(job) == [AnalysisOutcome.COMPLETED, AnalysisOutcome.COMPLETED, None]
    return job


def add_second_job(service: Service, first: IndexJob) -> IndexJob:
    """The backend asks for the same video again, as it does after a model was replaced."""
    second = IndexJob.queued(uuid4(), first.video_id, first.storage_key, datetime.now(UTC))
    with service.sessions.begin() as session:
        IndexJobRepository(session).add_if_absent(second)
    return second


def calls(service: Service) -> dict[AnalysisKind, int]:
    return {SPEECH: len(service.speech.clips), TEXT: len(service.text.calls), VECTORS: len(service.vectors.calls)}


@pytest.mark.parametrize("kind", EVIDENCE_KINDS)
@pytest.mark.parametrize("change", [{"name": "other"}, {"version": "2"}, {"settings": "language=he"}])
def test_a_new_job_with_one_changed_model_repeats_only_its_analysis(
    service: Service, video: Path, kind: AnalysisKind, change: dict[str, str]
) -> None:
    first = service.add(video)
    service.attempt()
    evidence_before = {other: service.results.evidence(first.id, other) for other in EVIDENCE_KINDS}
    model = getattr(service, ATTRIBUTES[kind])
    model.identity = replace(model.identity, **change)

    second = add_second_job(service, first)
    service.attempt()

    assert_complete(service, second)
    assert calls(service) == {other: 6 if other == kind else 3 for other in EVIDENCE_KINDS}
    for other in EVIDENCE_KINDS:
        uses_the_same_run = service.results.run(first.id, other).id == service.results.run(second.id, other).id
        assert uses_the_same_run == (other != kind)
    assert {other: service.results.evidence(first.id, other) for other in EVIDENCE_KINDS} == evidence_before, (
        "the results of the first model stay, for a comparison or a way back"
    )


def test_a_new_job_without_a_change_repeats_nothing(service: Service, video: Path) -> None:
    first = service.add(video)
    service.attempt()

    second = add_second_job(service, first)
    service.attempt()

    assert_complete(service, second)
    assert calls(service) == {SPEECH: 3, TEXT: 3, VECTORS: 3}


def test_another_batch_size_repeats_only_its_own_analysis(service: Service, video: Path) -> None:
    first = service.add(video)
    service.attempt()

    second = add_second_job(service, first)
    service.attempt(service.stages(speech_batch_ms=5000))
    assert calls(service) == {SPEECH: 5, TEXT: 3, VECTORS: 3}
    assert_complete(service, second)

    third = add_second_job(service, first)
    service.attempt(service.stages(speech_batch_ms=5000, text_batch=5))
    assert calls(service) == {SPEECH: 5, TEXT: 5, VECTORS: 3}
    assert_complete(service, third)


def test_a_real_and_a_simulated_model_never_share_a_run(service: Service, video: Path) -> None:
    first = service.add(video)
    service.attempt()
    service.text.identity = replace(service.text.identity, is_simulated=False)

    second = add_second_job(service, first)
    service.attempt()

    assert service.results.run(first.id, TEXT).id != service.results.run(second.id, TEXT).id


def test_the_same_file_of_another_video_is_analysed_on_its_own(service: Service, video: Path) -> None:
    """So deleting one of the videos cannot take the results of the other."""
    service.add(video)
    service.attempt()
    service.add(video)
    service.attempt()

    assert calls(service) == {SPEECH: 6, TEXT: 6, VECTORS: 6}


def replace_secretly(file: Path) -> None:
    """Another content, with the size and the modification time of before."""
    before = file.stat()
    content = bytearray(file.read_bytes())
    content[len(content) // 2] ^= 1
    file.write_bytes(content)
    os.utime(file, ns=(before.st_atime_ns, before.st_mtime_ns))
    assert (file.stat().st_size, file.stat().st_mtime_ns) == (before.st_size, before.st_mtime_ns)


def test_a_file_replaced_between_two_attempts_is_noticed_in_spite_of_equal_size_and_time(
    service: Service, video: Path
) -> None:
    job = stop_before_the_vectors(service, video)
    file = service.storage / job.storage_key
    replace_secretly(file)

    service.attempt()

    finished = stored(service.sessions, job)
    assert finished.status == JobStatus.SUCCEEDED
    assert finished.video_sha256 == hashlib.sha256(file.read_bytes()).hexdigest()
    assert len(service.speech.clips) == 6, "the speech of the earlier file is not used"


def test_a_file_that_looks_damaged_because_it_is_being_replaced_is_tried_again(service: Service, video: Path) -> None:
    job = service.add(video)
    file = service.storage / job.storage_key
    complete = file.read_bytes()
    pipeline = service.pipeline(service.analysis())
    real_read = pipeline._probe.read

    def read_the_half_written_file(found: Path, stop_requested: Event) -> VideoFacts:
        file.write_bytes(complete[:1000])
        return real_read(found, stop_requested)

    pipeline._probe.read = read_the_half_written_file
    IndexJobWorker(service.sessions, pipeline, retry_delay_seconds=0).run_once()
    waiting = stored(service.sessions, job)
    assert (waiting.status, waiting.attempts) == (JobStatus.QUEUED, 1)

    file.write_bytes(complete)
    service.attempt()
    assert_complete(service, job)


@pytest.mark.parametrize("kind", EVIDENCE_KINDS)
def test_a_file_that_changes_during_an_analysis_is_not_mixed(service: Service, video: Path, kind: AnalysisKind) -> None:
    job = service.add(video)
    file = service.storage / job.storage_key

    def replace_the_file(call_number: int) -> None:
        if call_number == 2 and not has_happened:
            has_happened.append(True)
            file.write_bytes(video.read_bytes() + b"\0")

    has_happened: list[bool] = []
    make = {SPEECH: FakeSpeechRecognizer, TEXT: FakeTextDetector, VECTORS: FakeImageEncoder}[kind]
    setattr(service, ATTRIBUTES[kind], make(before_call=replace_the_file))

    service.attempt()
    assert stored(service.sessions, job).status == JobStatus.QUEUED
    assert service.results.batches_done(job.id, kind) == 1, "the batch during which it changed is not saved"

    service.attempt()
    assert_complete(service, job)
    assert stored(service.sessions, job).video_sha256 == hashlib.sha256(file.read_bytes()).hexdigest()
    runs = service.results.runs_of_video(job.video_id, SPEECH)
    assert len({run.source for run in runs}) == 2, "speech belongs to the exact file"


@pytest.mark.parametrize("kind", EVIDENCE_KINDS)
def test_a_model_that_changes_in_the_middle_is_not_mixed_with_the_old_one(
    service: Service, video: Path, kind: AnalysisKind
) -> None:
    job = service.add(video)
    make = {SPEECH: FakeSpeechRecognizer, TEXT: FakeTextDetector, VECTORS: FakeImageEncoder}[kind]
    setattr(service, ATTRIBUTES[kind], make(before_call=fail_in_call(3, TemporaryProcessingError("made up"))))
    service.attempt()
    assert service.results.batches_done(job.id, kind) == 2

    setattr(service, ATTRIBUTES[kind], make(version="2"))
    service.attempt()

    assert_complete(service, job)
    assert service.results.run(job.id, kind).model_version == "2"
    assert [run.batches_done for run in service.results.runs_of_video(job.video_id, kind)] == [2, 3]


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
    same_description = FrameExtractor(a_decoder(), 500, 1280).description
    monkeypatch.setattr(FrameExtractor, "description", same_description)
    monkeypatch.setattr("app.indexing.frame_extractor.JPEG_QUALITY", 20)
    service.files.path(job.id, 3000).unlink()

    service.attempt()

    assert_complete(service, job)
    assert len(service.text.calls) == 6


def damage(picture: Path) -> None:
    """Changes the content and keeps the size, as a failing disk can do."""
    content = bytearray(picture.read_bytes())
    middle = len(content) // 2
    content[middle] ^= 0xFF
    picture.write_bytes(content)


def assert_results_belong_to_the_pictures(service: Service, job: IndexJob) -> None:
    assert_complete(service, job)
    with service.sessions.begin() as session:
        collected = VisualEvidenceRepository(session).find_all(job.id)
    pictures = [Picture(kept.time_ms, service.files.path(job.id, kept.time_ms), kept.sha256) for kept in collected]
    assert not any(picture.has_changed() for picture in pictures), "the files are the pictures that were collected"
    expected = [vector.values for vector in FakeImageEncoder().encode(pictures)]
    saved = [vector.values for vector in service.results.evidence(job.id, VECTORS)]
    assert saved == [pytest.approx(values) for values in expected]


def test_a_picture_that_changed_between_two_attempts_is_not_analysed(service: Service, video: Path) -> None:
    job = stop_before_the_vectors(service, video)
    damage(service.files.path(job.id, 5000))
    service.vectors = FakeImageEncoder()

    service.attempt()

    assert_results_belong_to_the_pictures(service, job)


@pytest.mark.parametrize("kind", [TEXT, VECTORS])
def test_what_was_made_from_a_changed_picture_is_not_saved(service: Service, video: Path, kind: AnalysisKind) -> None:
    """It changes after it was collected, and before or while a model reads it."""
    job = service.add(video)

    def damage_in_the_second_batch(call_number: int) -> None:
        if call_number == 2:
            damage(service.files.path(job.id, 5000))

    model = {TEXT: FakeTextDetector, VECTORS: FakeImageEncoder}[kind]
    setattr(service, ATTRIBUTES[kind], model(before_call=damage_in_the_second_batch))
    service.attempt()
    assert stored(service.sessions, job).status == JobStatus.QUEUED
    assert service.results.batches_done(job.id, kind) == 1, "only the batch before"

    setattr(service, ATTRIBUTES[kind], model())
    service.attempt()

    assert_results_belong_to_the_pictures(service, job)
    assert len(getattr(service, ATTRIBUTES[kind]).calls) == 2, "the batch that was saved is not repeated"


def test_a_model_that_fails_because_of_a_changed_picture_does_not_fail_the_job(service: Service, video: Path) -> None:
    job = service.add(video)

    def damage_and_fail(call_number: int) -> None:
        damage(service.files.path(job.id, 0))
        raise ValueError("made up: not a picture")

    service.vectors = FakeImageEncoder(before_call=damage_and_fail)
    service.attempt()
    service.vectors = FakeImageEncoder()
    service.attempt()

    assert_results_belong_to_the_pictures(service, job)


def test_results_from_before_the_pictures_were_checked_are_not_used_again(
    service: Service, video: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    with monkeypatch.context() as earlier:
        earlier.setattr("app.indexing.analysis_stages.PICTURE_METHOD_VERSION", 1)
        first = service.add(video)
        service.attempt()
    service.text, service.vectors = FakeTextDetector(), FakeImageEncoder()
    speech_calls = len(service.speech.clips)

    second = add_second_job(service, first)
    service.attempt()

    assert_complete(service, second)
    assert (len(service.text.calls), len(service.vectors.calls)) == (3, 3)
    assert len(service.speech.clips) == speech_calls, "the speech does not depend on the pictures"
    assert service.results.runs_of_video(first.video_id, VECTORS)[0].batches_done == 3, "nothing is deleted"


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
