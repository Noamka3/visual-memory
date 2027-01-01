"""From a request to its result: the real service, database and ffprobe, with made-up videos."""

import time
from collections.abc import Iterator
from contextlib import contextmanager
from datetime import UTC, datetime
from functools import cache
from pathlib import Path
from threading import Event
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import func, select
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import SearchIndexRow, ThumbnailRow
from app.decoding.container_sandbox import DecoderNotReadyError
from app.indexing import pipeline as pipeline_module
from app.indexing.analysis_results import EVIDENCE_KINDS
from app.indexing.analysis_step import AnalysisStep
from app.indexing.database_analysis_results import DatabaseAnalysisResults
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.evidence_step import EvidenceLimits, EvidenceStep
from app.indexing.frame_extractor import FrameExtractor
from app.indexing.frame_selection import SelectionRule
from app.indexing.index_step import IndexStep
from app.indexing.pipeline import IndexingPipeline
from app.indexing.search_index import SegmentSettings
from app.indexing.text_vector_step import TextVectorStep
from app.indexing.thumbnail_maker import ThumbnailMaker, is_acceptable_jpeg
from app.indexing.video_files import FILE_MISSING, VideoFiles
from app.indexing.video_probe import DAMAGED, NOT_SUPPORTED, TOO_MANY_STREAMS, VideoProbe
from app.jobs.errors import JobNotRunningError
from app.jobs.index_job import AttemptLimits, IndexJob, JobStatus
from app.jobs.worker import IndexJobWorker
from app.main import create_app
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.thumbnail_repository import ThumbnailRepository
from tests.conftest import THIS_COMPUTER
from tests.decoders import a_decoder, a_sandbox
from tests.indexing.media import PICTURE, ffmpeg, make_silent_video, make_webm_with
from tests.indexing.test_external_program import is_running
from tests.integration.conftest import IsolatedDatabase
from tests.integration.worker_helpers import SHORT_WAIT, add_job, stored, wait_until

pytestmark = pytest.mark.integration


@pytest.fixture
def storage(tmp_path: Path) -> Path:
    (tmp_path / "storage" / "videos").mkdir(parents=True)
    return tmp_path / "storage"


@contextmanager
def running_service(
    database: IsolatedDatabase, storage: Path, ffprobe: str | None = None, **settings: object
) -> Iterator[TestClient]:
    all_settings = {"worker_enabled": True, "worker_idle_seconds": SHORT_WAIT, "video_storage_dir": storage, **settings}
    application = create_app(database.ai_settings(**all_settings), lambda _: a_sandbox(ffprobe=ffprobe))
    with TestClient(application, base_url=THIS_COMPUTER) as client:
        yield client


def send_job(client: TestClient) -> tuple[str, str]:
    """Returns the job's address and the video's storage key."""
    video_id, job_id = uuid4(), uuid4()
    storage_key = f"videos/{video_id}.mp4"
    request = {"jobId": str(job_id), "videoId": str(video_id), "storageKey": storage_key}
    assert client.post("/v1/index-jobs", json=request).status_code == 202
    return f"/v1/index-jobs/{job_id}", storage_key


def finished(client: TestClient, address: str) -> dict:
    wait_until(lambda: client.get(address).json()["status"] in ("SUCCEEDED", "FAILED"))
    return client.get(address).json()


@cache
def real_probe() -> VideoProbe:
    """Not made when this file is loaded: the end-to-end job of CI loads it too, and has no ffprobe."""
    return VideoProbe(a_decoder(), 30, 300)


def pipeline(
    sessions: sessionmaker[Session], storage: Path, thumbnail_maker: ThumbnailMaker | None = None
) -> IndexingPipeline:
    evidence_step = EvidenceStep(
        sessions,
        EvidenceFiles(evidence_dir(storage)),
        FrameExtractor(a_decoder(), 500, 1280),
        real_probe(),
        SelectionRule(),
        EvidenceLimits(min_free_disk_bytes=0),
        60,
    )
    results, settings = DatabaseAnalysisResults(sessions), SegmentSettings(10_000, 2000)
    analysis = AnalysisStep(EVIDENCE_KINDS, stages=[], results=results)
    text_vectors = TextVectorStep(sessions, results, settings, encoder=None)
    maker = thumbnail_maker or ThumbnailMaker(a_decoder(), 20, 60)
    index = IndexStep(sessions, settings)
    return IndexingPipeline(
        sessions, VideoFiles(storage), real_probe(), maker, evidence_step, analysis, text_vectors, index
    )


def evidence_dir(storage: Path) -> Path:
    return storage.parent / "evidence"


def thumbnail_of(sessions: sessionmaker[Session], job: IndexJob) -> bytes | None:
    with sessions.begin() as session:
        return ThumbnailRepository(session).find(job.id)


def test_bad_videos_fail_with_a_reason_and_the_next_one_succeeds(
    migrated_database: IsolatedDatabase,
    sessions: sessionmaker[Session],
    storage: Path,
    caplog: pytest.LogCaptureFixture,
) -> None:
    good_video = make_silent_video(storage / "example.mp4").read_bytes()

    # The worker is started only after all jobs wait, so that the order is certain.
    with running_service(migrated_database, storage, worker_enabled=False) as client:
        missing, _ = send_job(client)
        damaged, damaged_key = send_job(client)
        good, good_key = send_job(client)
    (storage / damaged_key).write_bytes(good_video[:1000])
    (storage / good_key).write_bytes(good_video)

    with caplog.at_level("DEBUG"), running_service(migrated_database, storage) as client:
        good_answer = finished(client, good)
        missing_answer = client.get(missing).json()
        damaged_answer = client.get(damaged).json()

    assert (missing_answer["status"], missing_answer["error"]) == ("FAILED", FILE_MISSING)
    assert (damaged_answer["status"], damaged_answer["error"]) == ("FAILED", DAMAGED)
    assert damaged_answer["currentStep"] == "probe"
    assert (good_answer["status"], good_answer["durationMs"], good_answer["error"]) == ("SUCCEEDED", 2000, None)
    everything_said = caplog.text + str([missing_answer, damaged_answer, good_answer])
    for private in (str(storage), damaged_key, good_key, "h264", "moov"):
        assert private not in everything_said


def test_refused_videos_fail_at_the_first_attempt_and_their_texts_stay_out_of_the_log(
    sessions: sessionmaker[Session], storage: Path, tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    title = ["-metadata", "title=PRIVATE-TITLE"]
    rare = make_webm_with(tmp_path / "rare.webm", *PICTURE, *title, "-c:v", "magicyuv")
    twenty_streams = [*["-map", "0:v"] * 20, "-c:v", "libx264", "-pix_fmt", "yuv420p"]
    crowded = make_webm_with(tmp_path / "crowded.webm", *PICTURE, *title, *twenty_streams)

    with caplog.at_level("DEBUG"):
        for video, reason in ((rare, NOT_SUPPORTED), (crowded, TOO_MANY_STREAMS)):
            job = add_job(sessions)
            (storage / job.storage_key).write_bytes(video.read_bytes())
            IndexJobWorker(sessions, pipeline(sessions, storage)).run_once()

            failed = stored(sessions, job)
            assert (failed.status, failed.attempts, failed.error_message) == (JobStatus.FAILED, 1, reason)
            assert failed.current_step == "probe"

    for text in ("PRIVATE-TITLE", "magicyuv", "whitelist", "max_streams", str(storage)):
        assert text not in caplog.text


def test_a_shutdown_during_ffprobe_puts_the_job_back(
    migrated_database: IsolatedDatabase, sessions: sessionmaker[Session], storage: Path, tmp_path: Path
) -> None:
    started = tmp_path / "started"
    slow_ffprobe = tmp_path / "slow-ffprobe"
    slow_ffprobe.write_text(f"#!/bin/sh\necho $$ > {started}\nexec /bin/sleep 60\n")
    slow_ffprobe.chmod(0o755)
    job = add_job(sessions)
    (storage / job.storage_key).write_bytes(b"video")

    with running_service(migrated_database, storage, ffprobe=str(slow_ffprobe)):
        wait_until(lambda: started.exists() and started.read_text().endswith("\n"))
        shutdown_began = time.monotonic()

    assert time.monotonic() - shutdown_began < 3
    assert stored(sessions, job) == job, "the job waits again, and the attempt does not count"
    # It was started by the script around it, so the system has to clean up after it, which can take a moment.
    wait_until(lambda: not is_running(int(started.read_text())))


def test_the_service_does_not_start_without_its_decoder(migrated_database: IsolatedDatabase) -> None:
    with pytest.raises(DecoderNotReadyError, match="missing"):
        create_app(migrated_database.ai_settings(worker_enabled=True, decoder_image="visual-memory-decoder:no-such"))


def test_without_a_worker_no_decoder_is_needed(migrated_database: IsolatedDatabase) -> None:
    create_app(migrated_database.ai_settings(worker_enabled=False, decoder_image="visual-memory-decoder:no-such"))


def test_a_storage_that_comes_back_does_not_cost_the_video(sessions: sessionmaker[Session], tmp_path: Path) -> None:
    storage = tmp_path / "storage"
    job = add_job(sessions)
    worker = IndexJobWorker(sessions, pipeline(sessions, storage), retry_delay_seconds=0)

    worker.run_once()
    assert stored(sessions, job).status == JobStatus.QUEUED

    (storage / "videos").mkdir(parents=True)
    make_silent_video(storage / job.storage_key)
    worker.run_once()
    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert stored(sessions, job).duration_ms == 2000


# --- Thumbnail -------------------------------------------------------------------------------------


@pytest.fixture
def job(sessions: sessionmaker[Session], storage: Path) -> IndexJob:
    """A waiting job with a good video."""
    job = add_job(sessions)
    make_silent_video(storage / job.storage_key)
    return job


def test_the_thumbnail_is_saved_with_the_job(sessions: sessionmaker[Session], storage: Path, job: IndexJob) -> None:
    IndexJobWorker(sessions, pipeline(sessions, storage)).run_once()

    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert is_acceptable_jpeg(thumbnail_of(sessions, job))


def test_duration_and_step_can_be_seen_while_the_thumbnail_is_made(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob, tmp_path: Path
) -> None:
    seen = []

    class LookingMaker(ThumbnailMaker):
        def make(self, *_: object) -> None:
            seen.append(stored(sessions, job))

    looking = pipeline(sessions, storage, LookingMaker(a_decoder(), 20, 60))
    IndexJobWorker(sessions, looking).run_once()

    assert [(now.status, now.current_step, now.duration_ms) for now in seen] == [("RUNNING", "thumbnail", 2000)]


def test_a_failing_ffmpeg_does_not_fail_the_video(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob
) -> None:
    IndexJobWorker(
        sessions, pipeline(sessions, storage, ThumbnailMaker(a_decoder(ffmpeg="/usr/bin/false"), 20, 60))
    ).run_once()

    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert stored(sessions, job).duration_ms == 2000
    assert thumbnail_of(sessions, job) is None


def test_a_crash_after_the_thumbnail_leaves_one_thumbnail(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob
) -> None:
    """The first process ends after it saved the picture and before it saved the end of the job."""
    with sessions.begin() as session:
        running = IndexJobRepository(session).claim_next(datetime.now(UTC))
    pipeline(sessions, storage).process(running, Event())
    first_thumbnail = thumbnail_of(sessions, job)
    assert stored(sessions, job).status == JobStatus.RUNNING

    IndexJobWorker(sessions, pipeline(sessions, storage)).run_once()

    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert thumbnail_of(sessions, job) == first_thumbnail
    with sessions.begin() as session:
        assert session.scalar(select(func.count()).select_from(ThumbnailRow)) == 1


def test_a_later_attempt_without_a_picture_keeps_the_thumbnail_of_an_earlier_one(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob
) -> None:
    with sessions.begin() as session:
        running = IndexJobRepository(session).claim_next(datetime.now(UTC))
    pipeline(sessions, storage).process(running, Event())
    first_thumbnail = thumbnail_of(sessions, job)
    assert is_acceptable_jpeg(first_thumbnail)

    IndexJobWorker(
        sessions, pipeline(sessions, storage, ThumbnailMaker(a_decoder(ffmpeg="/usr/bin/false"), 20, 60))
    ).run_once()

    assert (stored(sessions, job).status, stored(sessions, job).attempts) == (JobStatus.SUCCEEDED, 2)
    assert thumbnail_of(sessions, job) == first_thumbnail


def test_a_database_failure_while_saving_the_thumbnail_is_temporary(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob
) -> None:
    class RefusingRepository(ThumbnailRepository):
        def save(self, *_: object) -> None:
            raise OperationalError("INSERT", {}, Exception("connection lost"))

    with pytest.MonkeyPatch.context() as patch:
        patch.setattr(pipeline_module, "ThumbnailRepository", RefusingRepository)
        IndexJobWorker(sessions, pipeline(sessions, storage), retry_delay_seconds=0).run_once()
    assert stored(sessions, job).status == JobStatus.QUEUED
    assert stored(sessions, job).duration_ms == 2000, "what was saved before the failure is kept"

    IndexJobWorker(sessions, pipeline(sessions, storage)).run_once()
    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert is_acceptable_jpeg(thumbnail_of(sessions, job))


def test_a_shutdown_while_the_thumbnail_is_made_puts_the_job_back(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob, tmp_path: Path
) -> None:
    started = tmp_path / "started"
    slow_ffmpeg = tmp_path / "slow-ffmpeg"
    slow_ffmpeg.write_text(f"#!/bin/sh\ntouch {started}\nexec /bin/sleep 60\n")
    slow_ffmpeg.chmod(0o755)
    worker = IndexJobWorker(
        sessions,
        pipeline(sessions, storage, ThumbnailMaker(a_decoder(ffmpeg=str(slow_ffmpeg)), 20, 60)),
        idle_seconds=SHORT_WAIT,
    )

    worker.start()
    wait_until(started.exists)

    assert worker.stop()
    assert (stored(sessions, job).status, stored(sessions, job).attempts) == (JobStatus.QUEUED, 0)


def test_a_job_that_no_longer_runs_gets_no_thumbnail(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob
) -> None:
    not_claimed = stored(sessions, job)

    with pytest.raises(JobNotRunningError):
        pipeline(sessions, storage).process(not_claimed, Event())

    assert stored(sessions, job) == not_claimed
    assert thumbnail_of(sessions, job) is None


def test_the_attempt_limits_of_the_settings_reach_the_worker(
    migrated_database: IsolatedDatabase, monkeypatch: pytest.MonkeyPatch
) -> None:
    given: list[AttemptLimits] = []
    monkeypatch.setattr("app.main.IndexJobWorker", lambda sessions, pipeline, limits, *_: given.append(limits))

    create_app(
        migrated_database.ai_settings(worker_enabled=True, worker_max_attempts=2, worker_max_total_attempts=7),
        lambda _: a_sandbox(),
    )

    assert given == [AttemptLimits(without_progress=2, total=7)]


# --- Search index ----------------------------------------------------------------------------------


def test_without_a_model_the_job_succeeds_without_an_index_and_leaves_the_file_alone(
    sessions: sessionmaker[Session], storage: Path, caplog: pytest.LogCaptureFixture
) -> None:
    job = add_job(sessions)
    video = storage / job.storage_key
    ffmpeg("-f", "lavfi", "-i", "testsrc=size=64x48:rate=5:duration=20", "-c:v", "libx264", video)
    content_before, changed_before = video.read_bytes(), video.stat().st_mtime_ns

    with caplog.at_level("INFO"):
        IndexJobWorker(sessions, pipeline(sessions, storage)).run_once()

    assert stored(sessions, job).status == JobStatus.SUCCEEDED
    assert "no search index, because nothing was analysed" in caplog.text
    with sessions.begin() as session:
        assert session.scalar(select(func.count()).select_from(SearchIndexRow)) == 0
    assert (video.read_bytes(), video.stat().st_mtime_ns) == (content_before, changed_before)
    assert list(video.parent.iterdir()) == [video]


def test_the_segment_settings_of_the_service_reach_the_index_step(
    migrated_database: IsolatedDatabase, monkeypatch: pytest.MonkeyPatch
) -> None:
    given: list[SegmentSettings] = []
    monkeypatch.setattr("app.main.IndexStep", lambda sessions, settings: given.append(settings))

    create_app(migrated_database.ai_settings(worker_enabled=True, segment_length_ms=6000, segment_overlap_ms=500))

    assert given == [SegmentSettings(length_ms=6000, overlap_ms=500)]


# --- Visual evidence -------------------------------------------------------------------------------


def test_the_service_collects_the_evidence(
    migrated_database: IsolatedDatabase, sessions: sessionmaker[Session], storage: Path, tmp_path: Path
) -> None:
    with running_service(migrated_database, storage, worker_enabled=False) as client:
        address, storage_key = send_job(client)
    make_silent_video(storage / storage_key)

    with running_service(migrated_database, storage, evidence_dir=tmp_path / "evidence") as client:
        assert finished(client, address)["status"] == "SUCCEEDED"

    job_id = address.rsplit("/", 1)[1]
    assert (tmp_path / "evidence" / job_id / "0.jpg").is_file()


def test_a_video_that_fails_in_a_late_step_says_which(
    sessions: sessionmaker[Session], storage: Path, job: IndexJob
) -> None:
    indexing = pipeline(sessions, storage)
    indexing._evidence_step._limits = EvidenceLimits(picture_bytes=10, min_free_disk_bytes=0)

    IndexJobWorker(sessions, indexing).run_once()

    failed = stored(sessions, job)
    assert (failed.status, failed.current_step) == (JobStatus.FAILED, "visual evidence")
    assert failed.duration_ms == 2000
