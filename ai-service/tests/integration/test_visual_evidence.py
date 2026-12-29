"""EvidenceStep with a real database, real files and the real ffmpeg: storage, limits and crashes."""

import hashlib
import os
import shutil
import subprocess
import time
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import replace
from datetime import UTC, datetime
from functools import cache
from pathlib import Path
from threading import Event
from uuid import UUID

import pytest
from sqlalchemy import select, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import VisualEvidenceRow
from app.indexing import evidence_step
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.evidence_step import (
    DISK_FULL,
    NOT_DECODABLE,
    TOO_LARGE,
    EvidenceLimits,
    EvidenceStep,
    find_cut_off_seconds,
    where_to_begin_reading,
    with_the_last_picture,
)
from app.indexing.external_program import find_required_program
from app.indexing.frame_extractor import DifferentPictures, FrameExtractor
from app.indexing.frame_selection import SelectionRule
from app.indexing.jpeg import read_jpeg_size
from app.indexing.video_facts import MAX_DURATION_MS, VideoFacts
from app.indexing.video_files import VIDEO_CHANGED, FileState, SourceVideo
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import JobNotRunningError, ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.jobs.index_job import IndexJob
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.visual_evidence_repository import VisualEvidenceRepository
from tests.indexing.media import ffmpeg, make_video_with_times, shorten_without_encoding
from tests.indexing.pictures import make_video_of, plain, slide
from tests.integration.worker_helpers import add_job, stored, wait_until

pytestmark = pytest.mark.integration

PART_MS = 4000
NO_LIMITS = EvidenceLimits(min_free_disk_bytes=0)


class CrashError(BaseException):
    """Ends the step at once, like a killed process: no handler for ordinary errors sees it."""


@pytest.fixture(autouse=True)
def short_parts(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(evidence_step, "PART_MS", PART_MS)


@pytest.fixture
def root(tmp_path: Path) -> Path:
    return tmp_path / "evidence"


@pytest.fixture
def video(tmp_path: Path) -> Path:
    """Ten slides of one second each, so ten pictures in three parts."""
    slides = [(slide(paper=250, ink=20, seed=number), 1) for number in range(10)]
    return make_video_of(slides, tmp_path / "video.mp4")


@pytest.fixture
def job(sessions: sessionmaker[Session]) -> IndexJob:
    return claimed_job(sessions)


def claimed_job(sessions: sessionmaker[Session]) -> IndexJob:
    add_job(sessions)
    with sessions.begin() as session:
        return IndexJobRepository(session).claim_next(datetime.now(UTC))


@cache
def real_probe() -> VideoProbe:
    """Not made when this file is loaded: the end-to-end job of CI loads it too, and has no ffprobe."""
    return VideoProbe(find_required_program("ffprobe"), 30, 300)


def step(
    sessions: sessionmaker[Session],
    root: Path,
    limits: EvidenceLimits = NO_LIMITS,
    files: EvidenceFiles | None = None,
    ffmpeg_program: str | None = None,
    max_side: int = 1280,
) -> EvidenceStep:
    extractor = FrameExtractor(ffmpeg_program or find_required_program("ffmpeg"), 500, max_side)
    return EvidenceStep(sessions, files or EvidenceFiles(root), extractor, real_probe(), SelectionRule(), limits, 60)


def facts_of(video: Path) -> VideoFacts:
    return real_probe().read(video, Event())


def run(a_step: EvidenceStep, job: IndexJob, video: Path, stop_requested: Event | None = None) -> IndexJob:
    return a_step.run(job, SourceVideo.look_at(video), facts_of(video), stop_requested or Event())


def rows(sessions: sessionmaker[Session], job: IndexJob) -> list[VisualEvidenceRow]:
    query = select(VisualEvidenceRow).where(VisualEvidenceRow.job_id == job.id).order_by(VisualEvidenceRow.time_ms)
    with sessions(expire_on_commit=False) as session:
        return list(session.scalars(query))


def times(sessions: sessionmaker[Session], job: IndexJob) -> list[int]:
    return [row.time_ms for row in rows(sessions, job)]


def file_times(root: Path, job: IndexJob) -> list[int]:
    return sorted(int(file.stem) for file in (root / str(job.id)).glob("*"))


def assert_complete(sessions: sessionmaker[Session], root: Path, job: IndexJob) -> None:
    """The evidence of the fixture's video, with exactly one whole file for every row, and nothing else."""
    assert times(sessions, job) == [number * 1000 for number in range(10)]
    assert file_times(root, job) == times(sessions, job)
    assert stored(sessions, job).evidence_until_ms == 10_000
    for row in rows(sessions, job):
        file = root / str(job.id) / f"{row.time_ms}.jpg"
        assert read_jpeg_size(file) == (row.width, row.height)
        assert file.stat().st_size == row.size_bytes
    assert list((root / ".incoming").iterdir()) == []


# --- The ordinary way ------------------------------------------------------------------------------


def test_every_slide_is_kept_with_its_time(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    finished = run(step(sessions, root), job, video)

    assert finished.evidence_until_ms == 10_000
    assert_complete(sessions, root, job)
    assert [row.observed_until_ms for row in rows(sessions, job)] == [number * 1000 for number in range(1, 11)]


def test_a_part_without_pictures_does_not_stop_the_step(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob
) -> None:
    picture = ["-f", "lavfi", "-i", "testsrc=size=64x48:rate=5:duration=2"]
    longer_sound = ["-f", "lavfi", "-i", "sine=duration=9"]
    ffmpeg(*picture, *longer_sound, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", tmp_path / "v.mp4")

    finished = run(step(sessions, root), job, tmp_path / "v.mp4")

    assert finished.evidence_until_ms >= 9000
    assert max(times(sessions, job)) < 2000


def test_a_recording_that_starts_late_keeps_the_times_of_the_player(
    sessions: sessionmaker[Session], root: Path, video: Path, tmp_path: Path, job: IndexJob
) -> None:
    ffmpeg("-i", video, "-c", "copy", "-output_ts_offset", "7.3", tmp_path / "late.mp4")

    run(step(sessions, root), job, tmp_path / "late.mp4")

    # The parts begin at 7.3, 11 and 15 s, and a look falls on every half second of the clock.
    assert times(sessions, job)[0] == 7300
    assert max(times(sessions, job)) == pytest.approx(16_300, abs=250)
    assert stored(sessions, job).evidence_until_ms == pytest.approx(17_300, abs=50)


# --- Crashes ---------------------------------------------------------------------------------------


class CrashingFiles(EvidenceFiles):
    """Ends the process while it publishes the files of the second part."""

    def __init__(self, root: Path, when: str) -> None:
        super().__init__(root)
        self._when = when
        self._published_parts = 0

    def publish(self, incoming_files: dict[int, Path], job_id: object) -> None:
        self._published_parts += 1
        is_second = self._published_parts == 2
        if is_second and self._when == "before":
            raise CrashError
        if is_second and self._when == "in the middle":
            first = dict(list(incoming_files.items())[:1])
            super().publish(first, job_id)
            raise CrashError
        super().publish(incoming_files, job_id)
        if is_second and self._when == "after":
            raise CrashError


@pytest.mark.parametrize("when", ["before", "in the middle", "after"])
def test_a_crash_around_the_publication_loses_only_the_part_and_leaves_nothing_behind(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, when: str
) -> None:
    with pytest.raises(CrashError):
        run(step(sessions, root, files=CrashingFiles(root, when)), job, video)

    after_the_crash = stored(sessions, job)
    assert after_the_crash.evidence_until_ms == PART_MS
    assert times(sessions, job) == [0, 1000, 2000, 3000]
    assert set(times(sessions, job)) <= set(file_times(root, job)), "a row never refers to a missing file"

    run(step(sessions, root), after_the_crash, video)
    assert_complete(sessions, root, job)


class LostCommit:
    """The connection breaks around the commit of the transaction that saves the second part."""

    def __init__(self, sessions: sessionmaker[Session], *, is_saved: bool, error: BaseException) -> None:
        self._sessions = sessions
        self._is_saved = is_saved
        self._error = error
        self._parts_saved = 0

    @contextmanager
    def begin(self) -> Iterator[Session]:
        is_second_part = False
        with self._sessions.begin() as session:
            yield session
            is_part = any(isinstance(sql, str) for sql in session.info.pop("parts", []))
            self._parts_saved += is_part
            is_second_part = is_part and self._parts_saved == 2
            if is_second_part and not self._is_saved:
                raise self._error
        if is_second_part:
            raise self._error


@pytest.fixture
def mark_saved_parts(monkeypatch: pytest.MonkeyPatch) -> None:
    """Lets LostCommit recognize the transactions that save a part."""
    original = VisualEvidenceRepository.add

    def add(repository: VisualEvidenceRepository, *arguments: object) -> None:
        original(repository, *arguments)
        repository._session.info.setdefault("parts", []).append("part")

    monkeypatch.setattr(VisualEvidenceRepository, "add", add)


@pytest.mark.usefixtures("mark_saved_parts")
@pytest.mark.parametrize("is_saved", [True, False], ids=["saved", "not saved"])
@pytest.mark.parametrize(
    "error", [CrashError(), OperationalError("COMMIT", {}, Exception("lost"))], ids=["crash", "lost connection"]
)
def test_an_uncertain_commit_is_settled_by_what_the_database_says(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, is_saved: bool, error: BaseException
) -> None:
    with pytest.raises(type(error)):
        run(step(LostCommit(sessions, is_saved=is_saved, error=error), root), job, video)

    known = stored(sessions, job)
    assert known.evidence_until_ms == (2 * PART_MS if is_saved else PART_MS)
    assert set(times(sessions, job)) <= set(file_times(root, job))
    kept_before = {time: (root / str(job.id) / f"{time}.jpg").stat().st_ino for time in times(sessions, job)}

    run(step(sessions, root), known, video)

    assert_complete(sessions, root, job)
    for time_ms, inode in kept_before.items():
        assert (root / str(job.id) / f"{time_ms}.jpg").stat().st_ino == inode, "files of saved rows are not touched"


def test_a_finished_step_can_run_again_and_changes_nothing(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    run(step(sessions, root), job, video)
    before = {file: file.stat().st_ino for file in (root / str(job.id)).iterdir()}

    run(step(sessions, root), stored(sessions, job), video)

    assert_complete(sessions, root, job)
    assert {file: file.stat().st_ino for file in (root / str(job.id)).iterdir()} == before


def test_a_file_without_a_row_is_removed(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    with pytest.raises(CrashError):
        run(step(sessions, root, files=CrashingFiles(root, "before")), job, video)
    (root / str(job.id) / "1234.jpg").write_bytes(b"left by an attempt that was interrupted")

    run(step(sessions, root), stored(sessions, job), video)

    assert_complete(sessions, root, job)


def test_a_missing_file_makes_the_evidence_start_anew(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    run(step(sessions, root), job, video)
    (root / str(job.id) / "3000.jpg").unlink()

    run(step(sessions, root), stored(sessions, job), video)

    assert_complete(sessions, root, job)


def test_other_settings_make_the_evidence_start_anew(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    with pytest.raises(CrashError):
        run(step(sessions, root, files=CrashingFiles(root, "before")), job, video)
    first_settings = stored(sessions, job).evidence_settings

    run(step(sessions, root, max_side=200), stored(sessions, job), video)

    assert_complete(sessions, root, job)
    assert {row.width for row in rows(sessions, job)} == {200}, "no picture made with the old settings is left"
    assert "side=1280" in first_settings
    assert "side=200" in stored(sessions, job).evidence_settings


@pytest.mark.parametrize("new_content", [b"", b"more than before" * 5000])
def test_a_picture_of_another_size_than_saved_makes_the_evidence_start_anew(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, new_content: bytes
) -> None:
    finished = run(step(sessions, root), job, video)
    (root / str(job.id) / "3000.jpg").write_bytes(new_content)

    run(step(sessions, root), finished, video)

    assert_complete(sessions, root, job)


def test_a_changed_picture_of_the_same_size_makes_the_evidence_start_anew(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    finished = run(step(sessions, root), job, video)
    picture = root / str(job.id) / "3000.jpg"
    original = picture.read_bytes()
    picture.write_bytes(original[:-1] + b"?")

    run(step(sessions, root), finished, video)

    assert_complete(sessions, root, job)
    assert picture.read_bytes() == original


def test_a_picture_that_cannot_be_read_makes_the_evidence_start_anew(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    finished = run(step(sessions, root), job, video)
    picture = root / str(job.id) / "3000.jpg"
    picture.unlink()
    # A link to itself exists and cannot be opened, for every user and on every system.
    picture.symlink_to(picture)

    run(step(sessions, root), finished, video)

    assert_complete(sessions, root, job)


def test_the_same_video_gives_the_same_identity_and_another_picture_another_one(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    a_step = step(sessions, root)
    first = a_step.collected_pictures(run(a_step, job, video))
    # A missing file makes the evidence start anew.
    (root / str(job.id) / "3000.jpg").unlink()
    second = a_step.collected_pictures(run(a_step, stored(sessions, job), video))
    assert first == second

    with sessions.begin() as session:
        session.execute(text("UPDATE visual_evidence SET time_ms = 3001 WHERE time_ms = 3000"))
    at_another_time = a_step.collected_pictures(job)
    with sessions.begin() as session:
        session.execute(
            text("UPDATE visual_evidence SET time_ms = 3000, sha256 = repeat('0', 64) WHERE time_ms = 3001")
        )
    with_other_content = a_step.collected_pictures(job)
    assert len({first.sha256, at_another_time.sha256, with_other_content.sha256}) == 3


def test_a_video_that_changes_between_two_attempts_starts_anew(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    run(step(sessions, root), job, video)
    video.write_bytes(video.read_bytes() + b"\0")

    finished = run(step(sessions, root), stored(sessions, job), video)

    assert_complete(sessions, root, job)
    assert finished.video_sha256 == hashlib.sha256(video.read_bytes()).hexdigest()


def test_a_video_replaced_in_the_middle_of_the_work_is_not_mixed_with_the_earlier_one(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, tmp_path: Path
) -> None:
    """The first part is saved, and the SHA-256 is not known yet. Size and modification time are restored."""
    stop_requested = Event()

    class StopsAfterThePart(EvidenceFiles):
        def publish(self, incoming_files: dict[int, Path], job_id: UUID) -> None:
            super().publish(incoming_files, job_id)
            stop_requested.set()

    with pytest.raises(ProcessingStoppedError):
        run(step(sessions, root, files=StopsAfterThePart(root)), job, video, stop_requested)
    assert times(sessions, job) == [0, 1000, 2000, 3000]
    before = video.stat()
    others = make_video_of(
        [(slide(paper=250, ink=20, seed=50 + number), 1) for number in range(10)], tmp_path / "o.mp4"
    )
    content = others.read_bytes()
    # The box "free" may contain anything, so both files can be made equally long.
    size = max(before.st_size, len(content) + 8)
    video.write_bytes(content + (size - len(content)).to_bytes(4, "big") + b"free" + bytes(size - len(content) - 8))
    os.utime(video, ns=(before.st_atime_ns, before.st_mtime_ns))

    finished = run(step(sessions, root), stored(sessions, job), video)

    undisturbed = claimed_job(sessions)
    expected = run(step(sessions, root), undisturbed, video)
    a_step = step(sessions, root)
    assert a_step.collected_pictures(finished).sha256 == a_step.collected_pictures(expected).sha256


def test_the_sha256_finds_a_change_that_the_state_of_the_file_does_not_show(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, monkeypatch: pytest.MonkeyPatch
) -> None:
    """On a file system with unreliable times, for example."""
    monkeypatch.setattr("app.indexing.video_files._state_of", lambda file: FileState(1, 1, 1))
    finished = run(step(sessions, root), job, video)
    video.write_bytes(video.read_bytes() + bytes(8))

    with pytest.raises(TemporaryProcessingError, match=VIDEO_CHANGED):
        run(step(sessions, root), finished, video)
    assert (times(sessions, job), stored(sessions, job).video_sha256) == ([], None)

    run(step(sessions, root), stored(sessions, job), video)
    assert_complete(sessions, root, job)


def test_a_video_that_changes_while_it_is_read_is_a_temporary_problem(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    class ChangesTheVideo(FrameExtractor):
        def extract(self, *arguments: object, **options: object) -> DifferentPictures:
            pictures = super().extract(*arguments, **options)
            video.write_bytes(video.read_bytes() + b"\0")
            return pictures

    a_step = step(sessions, root)
    a_step._extractor = ChangesTheVideo(find_required_program("ffmpeg"), 500, 1280)
    with pytest.raises(TemporaryProcessingError, match=VIDEO_CHANGED):
        run(a_step, job, video)

    run(step(sessions, root), stored(sessions, job), video)
    assert_complete(sessions, root, job)


def test_nothing_is_saved_for_a_job_that_no_longer_runs(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    with sessions.begin() as session:
        IndexJobRepository(session).save_if_running(job.fail("made up"))

    with pytest.raises(JobNotRunningError):
        run(step(sessions, root), job, video)

    assert times(sessions, job) == []


def test_an_ffmpeg_that_outlives_the_service_cannot_reach_the_next_attempt(root: Path, job: IndexJob) -> None:
    files = EvidenceFiles(root)
    picture_source = ["-re", "-f", "lavfi", "-i", "testsrc=size=64x48:rate=20:duration=30"]
    command = ["ffmpeg", "-v", "quiet", "-nostdin", *picture_source, f"{files.new_incoming_dir(job.id)}/%d.jpg"]
    with subprocess.Popen(command) as orphan:
        try:
            wait_until(lambda: len(list(root.rglob("*.jpg"))) > 0)
            next_attempt = files.new_incoming_dir(job.id)
            time.sleep(0.5)
            assert list(next_attempt.iterdir()) == []
        finally:
            orphan.kill()


def test_the_files_of_another_job_are_not_touched(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    run(step(sessions, root), job, video)
    add_job(sessions)
    with sessions.begin() as session:
        other = IndexJobRepository(session).claim_next(datetime.now(UTC))

    run(step(sessions, root), other, video)

    assert_complete(sessions, root, job)
    assert_complete(sessions, root, other)


# --- Limits ----------------------------------------------------------------------------------------


@pytest.mark.parametrize(
    "limits",
    [
        pytest.param(replace(NO_LIMITS, picture_bytes=1000), id="one picture"),
        pytest.param(replace(NO_LIMITS, incoming_bytes=20_000), id="files of one part"),
        pytest.param(replace(NO_LIMITS, bytes_per_hour=100_000), id="all kept pictures"),
    ],
)
def test_a_video_over_a_limit_fails_and_leaves_no_evidence(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, limits: EvidenceLimits
) -> None:
    with pytest.raises(ProcessingError, match=TOO_LARGE):
        run(step(sessions, root, limits), job, video)

    assert times(sessions, job) == []
    assert file_times(root, job) == []


def test_the_limit_of_a_video_grows_with_its_length() -> None:
    limits = EvidenceLimits(bytes_per_hour=500)

    assert [limits.for_video(hours * 3_600_000) for hours in (1, 2, 12)] == [500, 1000, 6000]
    assert limits.for_video(1000) == 500, "a short video has the room of one hour"


def test_a_disk_that_fills_up_during_the_work_is_a_temporary_problem(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    class ShrinkingDisk(EvidenceFiles):
        checks = 0

        def free_bytes(self) -> int:
            self.checks += 1
            return 0 if self.checks > 4 else 10_000

    limits = replace(NO_LIMITS, min_free_disk_bytes=5000)
    with pytest.raises(TemporaryProcessingError, match=DISK_FULL):
        run(step(sessions, root, limits, files=ShrinkingDisk(root)), job, video)

    run(step(sessions, root), stored(sessions, job), video)
    assert_complete(sessions, root, job)


def slow_ffmpeg(folder: Path, before_waiting: str) -> str:
    program = folder / "slow-ffmpeg"
    # The last argument that ends in %d.jpg is where the pictures go.
    program.write_text(
        f'#!/bin/sh\nfor a in "$@"; do case "$a" in *%d.jpg) out="${{a%/*}}" ;; esac; done\n{before_waiting}\n'
        "exec /bin/sleep 60\n"
    )
    program.chmod(0o755)
    return str(program)


def test_the_limits_are_checked_while_ffmpeg_is_still_writing(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, tmp_path: Path
) -> None:
    program = slow_ffmpeg(tmp_path, '/usr/bin/head -c 3000000 /dev/zero > "$out/0.jpg"')

    with pytest.raises(ProcessingError, match=TOO_LARGE):
        run(step(sessions, root, ffmpeg_program=program), job, video)

    assert file_times(root, job) == []
    assert list((root / ".incoming").iterdir()) == []


def test_a_shutdown_keeps_the_finished_parts(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, tmp_path: Path
) -> None:
    stop_requested = Event()

    class StoppingFiles(EvidenceFiles):
        def publish(self, *arguments: object) -> None:
            super().publish(*arguments)
            stop_requested.set()

    with pytest.raises(ProcessingStoppedError):
        run(step(sessions, root, files=StoppingFiles(root)), job, video, stop_requested)

    assert stored(sessions, job).evidence_until_ms == PART_MS
    run(step(sessions, root), stored(sessions, job), video)
    assert_complete(sessions, root, job)


# --- Never incomplete without saying so ------------------------------------------------------------


def damage_the_second_half(video: Path, target: Path) -> Path:
    codec = {".mp4": ["libx264", "-movflags", "+faststart"], ".webm": ["libvpx", "-b:v", "1M"]}[target.suffix]
    ffmpeg("-i", video, "-g", "5", "-c:v", *codec, target)
    content = target.read_bytes()
    target.write_bytes(content[: len(content) // 2] + b"\x55" * (len(content) - len(content) // 2))
    return target


@pytest.mark.parametrize("ending", ["mp4", "webm"])
def test_a_damaged_video_fails_and_leaves_no_evidence(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, tmp_path: Path, ending: str
) -> None:
    damaged = damage_the_second_half(video, tmp_path / f"damaged.{ending}")

    with pytest.raises(ProcessingError, match=NOT_DECODABLE):
        run(step(sessions, root), job, damaged)

    assert times(sessions, job) == []
    assert file_times(root, job) == []


class SilentExtractor(FrameExtractor):
    """Leaves out pictures without a word, as version 6.1 of ffmpeg does for a damaged video.

    With it, the tests do not depend on the installed version.
    """

    def __init__(self, unseen: set[int]) -> None:
        super().__init__(find_required_program("ffmpeg"), 500, 1280)
        self._unseen = unseen

    def extract(self, *arguments: object) -> DifferentPictures:
        different = super().extract(*arguments)
        return replace(different, seconds_seen=different.seconds_seen - self._unseen)


def step_that_misses(sessions: sessionmaker[Session], root: Path, unseen: set[int]) -> EvidenceStep:
    a_step = step(sessions, root)
    a_step._extractor = SilentExtractor(unseen)
    return a_step


@pytest.fixture
def long_video(tmp_path: Path) -> Path:
    """Four minutes in two parts: long enough for the share and the run to be told apart."""
    source = ["-f", "lavfi", "-i", "testsrc=size=64x48:rate=2:duration=240"]
    ffmpeg(*source, "-c:v", "libx264", "-pix_fmt", "yuv420p", tmp_path / "long.mp4")
    return tmp_path / "long.mp4"


@pytest.mark.parametrize(
    ("unseen", "is_accepted"),
    [
        pytest.param({10, 40, 70, 100, 130, 200}, True, id="single seconds here and there"),
        pytest.param(set(range(50, 55)), True, id="five in a row"),
        pytest.param(set(range(50, 56)), False, id="six in a row, only 5% of the part"),
        pytest.param(set(range(117, 122)), True, id="five in a row across two parts"),
        pytest.param(set(range(117, 123)), False, id="six in a row across two parts"),
        pytest.param(set(range(0, 120, 15)), False, id="none in a row, but too many"),
    ],
)
def test_how_much_may_be_missing(
    sessions: sessionmaker[Session],
    root: Path,
    long_video: Path,
    job: IndexJob,
    monkeypatch: pytest.MonkeyPatch,
    unseen: set[int],
    is_accepted: bool,
) -> None:
    monkeypatch.setattr(evidence_step, "PART_MS", 120_000)
    a_step = step_that_misses(sessions, root, unseen)

    if is_accepted:
        run(a_step, job, long_video)
        assert stored(sessions, job).evidence_missing_seconds == tuple(sorted(unseen)), "it is remembered"
        return
    with pytest.raises(ProcessingError, match=NOT_DECODABLE):
        run(a_step, job, long_video)
    assert times(sessions, job) == []
    assert stored(sessions, job).evidence_missing_seconds == ()


# --- Parts of a video that does not begin with a whole second --------------------------------------


def make_late_video(path: Path, picture_count: int) -> Path:
    """A picture at 1.5, 2.5, 3.5 s and so on. Without care, a part would end in the middle of a second."""
    source = ["-f", "lavfi", "-i", f"testsrc2=size=160x90:rate=1:duration={picture_count}"]
    ffmpeg(*source, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-output_ts_offset", "1.5", path)
    return path


def test_no_second_is_missing_because_two_parts_meet_in_it(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob
) -> None:
    video = make_late_video(tmp_path / "late.mp4", picture_count=13)

    finished = run(step(sessions, root), job, video)

    assert finished.evidence_missing_seconds == ()
    assert times(sessions, job) == list(range(1500, 14_000, 1000)), "the times of the file"


@pytest.mark.parametrize(
    ("unseen", "is_accepted"),
    [
        pytest.param(range(116, 121), True, id="five right before the border"),
        pytest.param(range(121, 126), True, id="five right after the border"),
        pytest.param(range(119, 124), True, id="five across the border"),
        pytest.param(range(115, 121), False, id="six right before the border"),
        pytest.param(range(121, 127), False, id="six right after the border"),
        pytest.param(range(119, 125), False, id="six across the border"),
        pytest.param([1], True, id="the first second, which has only its second half"),
    ],
)
def test_five_missing_seconds_are_accepted_and_six_not_wherever_the_border_is(
    sessions: sessionmaker[Session],
    root: Path,
    tmp_path: Path,
    job: IndexJob,
    monkeypatch: pytest.MonkeyPatch,
    unseen: list[int],
    is_accepted: bool,
) -> None:
    """The parts meet at 121 s."""
    video = make_late_video(tmp_path / "late.mp4", picture_count=241)
    monkeypatch.setattr(evidence_step, "PART_MS", 120_000)
    a_step = step_that_misses(sessions, root, set(unseen))

    if is_accepted:
        assert run(a_step, job, video).evidence_missing_seconds == tuple(unseen)
        return
    with pytest.raises(ProcessingError, match=NOT_DECODABLE):
        run(a_step, job, video)


def test_after_a_crash_the_parts_meet_at_the_same_places(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob
) -> None:
    video = make_late_video(tmp_path / "late.mp4", picture_count=13)

    with pytest.raises(CrashError):
        run(step(sessions, root, files=CrashingFiles(root, "in the middle")), job, video)
    after_the_crash = stored(sessions, job)
    assert after_the_crash.evidence_until_ms == 5000
    finished = run(step(sessions, root), after_the_crash, video)

    assert finished.evidence_missing_seconds == ()
    assert times(sessions, job) == file_times(root, job) == list(range(1500, 14_000, 1000))


@pytest.mark.parametrize(
    ("seconds_with_pictures", "begins_at_ms"),
    [
        pytest.param(range(1, 700), 583_000, id="pictures in every second"),
        pytest.param(range(1, 1000, 60), 1500, id="fewer pictures than necessary: from the beginning"),
        pytest.param(range(10, 700, 30), 100_000, id="two pictures in a minute"),
        pytest.param([1, *range(584, 700)], 1500, id="not before the first picture"),
    ],
)
def test_seventeen_seconds_with_a_picture_are_read_before_a_part(
    video: Path, seconds_with_pictures: list[int], begins_at_ms: int
) -> None:
    """H.264 and H.265 store a picture at most 16 places away from where it is shown."""
    facts = replace(facts_of(video), start_ms=1500, duration_ms=1_000_000)

    assert where_to_begin_reading(600_000, facts, set(seconds_with_pictures)) == begins_at_ms


@pytest.mark.parametrize("gap_seconds", [1, 20, 31, 60])
def test_no_picture_is_lost_if_the_next_key_frame_is_far_away(
    sessions: sessionmaker[Session],
    root: Path,
    tmp_path: Path,
    job: IndexJob,
    monkeypatch: pytest.MonkeyPatch,
    gap_seconds: int,
) -> None:
    """Like the recording of a screen: many pictures at first, and then a few with long gaps.

    ffmpeg can only begin at a key frame. For the second part it would choose the one after the picture
    at 300.2 s, and never decode this picture.
    """
    monkeypatch.setattr(evidence_step, "PART_MS", 300_000)
    pictures_before_the_border = 295 // gap_seconds
    first_after_a_gap = 300.2 - (pictures_before_the_border - 1) * gap_seconds
    key_frame = 100 + pictures_before_the_border
    time_of_picture = f"if(lt(N,100),N/25,{first_after_a_gap}+(N-100)*{gap_seconds})"
    video = tmp_path / "v.mp4"
    ffmpeg(
        *["-f", "lavfi", "-i", f"testsrc2=size=160x90:rate=25:duration={(key_frame + 3) / 25}"],
        *["-vf", f"settb=1/90000,setpts='({time_of_picture})*90000'", "-fps_mode", "passthrough"],
        *["-enc_time_base", "1/90000", "-c:v", "libx264", "-pix_fmt", "yuv420p"],
        *["-force_key_frames", f"expr:eq(n,{key_frame})", video],
    )

    finished = run(step(sessions, root), job, video)

    assert 300_200 in times(sessions, job)
    assert finished.evidence_missing_seconds == ()


def test_the_last_picture_is_kept_if_the_video_states_its_time_as_the_end(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob
) -> None:
    """As real recordings of Chrome do."""
    video = make_video_with_times(tmp_path / "v.mp4", list(range(10)))
    facts = replace(facts_of(video), duration_ms=9000)

    finished = step(sessions, root).run(job, SourceVideo.look_at(video), facts, Event())

    assert times(sessions, job)[-1] == 9000
    assert (finished.duration_ms, finished.evidence_missing_seconds) == (9001, ())
    assert stored(sessions, job).duration_ms == 9001, "the segments are made from it"


def test_the_last_picture_cannot_make_a_video_longer_than_the_limit(video: Path) -> None:
    facts = with_the_last_picture(facts_of(video), last_picture_ms=MAX_DURATION_MS)

    assert facts.duration_ms == MAX_DURATION_MS


def test_a_picture_with_an_abnormally_late_time_cannot_pass_the_limit(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, video: Path, job: IndexJob
) -> None:
    """Also if the file states a short length."""
    facts = facts_of(video)
    video = make_video_with_times(tmp_path / "late.mp4", [0, 1, 2, 13 * 3600])

    with pytest.raises(ProcessingError, match=NOT_DECODABLE):
        step(sessions, root).run(job, SourceVideo.look_at(video), facts, Event())

    assert times(sessions, job) == []


@pytest.mark.parametrize(
    ("end_ms", "stated_end_ms", "expected"),
    [
        pytest.param(60_000, 60_000, [], id="complete"),
        pytest.param(60_046, 60_000, [], id="longer than stated"),
        pytest.param(9_996, 10_003, [], id="complete, and stated a little too long, as WebM files do"),
        pytest.param(59_433, 60_000, [59], id="half a second is gone"),
        pytest.param(58_030, 60_000, [58, 59], id="also the second in which it was cut"),
        pytest.param(60_000, 62_500, [60, 61, 62], id="a stated end inside a second"),
    ],
)
def test_which_seconds_were_cut_off(end_ms: int, stated_end_ms: int, expected: list[int]) -> None:
    assert list(find_cut_off_seconds(end_ms, stated_end_ms)) == expected


def test_seconds_that_were_cut_off_at_the_end_are_noted_as_missing(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob
) -> None:
    """Few enough to go on, but nobody may say later that nothing happened in them."""
    video = tmp_path / "v.mp4"
    ffmpeg("-f", "lavfi", "-i", "testsrc2=size=64x48:rate=2:duration=60", "-c:v", "libx264", video)
    facts = replace(facts_of(video), duration_ms=63_000)

    for _ in range(2):  # a second attempt must not change anything
        finished = step(sessions, root).run(stored(sessions, job), SourceVideo.look_at(video), facts, Event())

        assert finished.evidence_missing_seconds == (60, 61, 62)
        assert stored(sessions, job).evidence_missing_seconds == (60, 61, 62)


@pytest.mark.parametrize("b_frames", ["0", "2"])
def test_a_video_that_was_trimmed_without_encoding_is_complete(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob, b_frames: str
) -> None:
    """The file still contains 40 s, with a key frame every 10 s, and shows 21 of them."""
    video = tmp_path / "v.mp4"
    source = ["-f", "lavfi", "-i", "testsrc2=size=160x90:rate=5:duration=40"]
    ffmpeg(*source, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "50", "-bf", b_frames, video)
    shorten_without_encoding(video, length_ms=21_000)

    finished = run(step(sessions, root), job, video)

    assert (finished.duration_ms, finished.evidence_missing_seconds) == (21_000, ())
    assert 19_000 < times(sessions, job)[-1] < 21_000


def test_a_job_that_was_begun_with_the_earlier_parts_starts_anew(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob, monkeypatch: pytest.MonkeyPatch
) -> None:
    with monkeypatch.context() as before_the_change:
        before_the_change.setattr(evidence_step, "ALGORITHM_VERSION", 1)
        with pytest.raises(CrashError):
            run(step(sessions, root, files=CrashingFiles(root, "before")), job, video)
    assert stored(sessions, job).evidence_settings.startswith("v1 ")

    run(step(sessions, root), stored(sessions, job), video)

    assert stored(sessions, job).evidence_settings.startswith("v2 ")
    assert_complete(sessions, root, job)


def test_a_gap_is_also_noticed_if_the_service_ended_in_the_middle_of_it(
    sessions: sessionmaker[Session], root: Path, long_video: Path, job: IndexJob, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(evidence_step, "PART_MS", 120_000)
    unseen = set(range(117, 123))
    first = step_that_misses(sessions, root, unseen)
    extract = first._extractor.extract

    def crash_in_the_second_part(video: Path, facts: VideoFacts, part: tuple[int, int], *others: object) -> object:
        if part[0] > 0:
            raise CrashError
        return extract(video, facts, part, *others)

    monkeypatch.setattr(first._extractor, "extract", crash_in_the_second_part)
    with pytest.raises(CrashError):
        run(first, job, long_video)
    assert stored(sessions, job).evidence_until_ms == 120_000

    with pytest.raises(ProcessingError, match=NOT_DECODABLE):
        run(step_that_misses(sessions, root, unseen), stored(sessions, job), long_video)


@pytest.mark.parametrize(
    ("stated_seconds", "real_seconds", "is_accepted"),
    [
        pytest.param(240, 240, True, id="complete"),
        pytest.param(240, 237, True, id="three seconds of four minutes"),
        pytest.param(240, 230, False, id="ten seconds: only 4%, but in a row"),
        pytest.param(10, 6, False, id="four seconds, but nearly half of a short video"),
    ],
)
def test_a_video_that_was_cut_off_shortly_before_its_end_is_noticed(
    sessions: sessionmaker[Session],
    root: Path,
    tmp_path: Path,
    job: IndexJob,
    stated_seconds: int,
    real_seconds: int,
    is_accepted: bool,
) -> None:
    source = ["-f", "lavfi", "-i", f"testsrc=size=64x48:rate=2:duration={real_seconds}"]
    ffmpeg(*source, "-c:v", "libvpx", "-b:v", "200k", tmp_path / "video.webm")
    facts = replace(facts_of(tmp_path / "video.webm"), duration_ms=stated_seconds * 1000)

    if is_accepted:
        finished = step(sessions, root).run(job, SourceVideo.look_at(tmp_path / "video.webm"), facts, Event())
        assert finished.evidence_until_ms == stated_seconds * 1000
        return
    with pytest.raises(ProcessingError, match=NOT_DECODABLE):
        step(sessions, root).run(job, SourceVideo.look_at(tmp_path / "video.webm"), facts, Event())


def test_unchanged_pictures_are_not_missing(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob
) -> None:
    """A slide that stays for two minutes: nearly all pictures are seen and not kept."""
    video = make_video_of([(slide(250, 20), 120)], tmp_path / "still.mp4")

    run(step(sessions, root), job, video)

    assert len(times(sessions, job)) < 120
    assert stored(sessions, job).evidence_missing_seconds == ()


def test_a_video_with_few_pictures_has_nothing_missing(
    sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob
) -> None:
    """Some screen recordings have a picture only when something changes. The seconds between have none."""
    source = ["-f", "lavfi", "-i", "testsrc=size=64x48:rate=1:duration=60"]
    only_every_ninth = ["-vf", "select='not(mod(n,9))'", "-fps_mode", "vfr"]
    ffmpeg(*source, *only_every_ninth, "-c:v", "libx264", "-pix_fmt", "yuv420p", tmp_path / "video.mp4")

    run(step(sessions, root), job, tmp_path / "video.mp4")

    assert stored(sessions, job).evidence_missing_seconds == ()


def test_a_small_damage_is_accepted(sessions: sessionmaker[Session], root: Path, tmp_path: Path, job: IndexJob) -> None:
    source = ["-f", "lavfi", "-i", "testsrc2=size=320x180:rate=10:duration=40"]
    ffmpeg(*source, "-c:v", "libx264", "-g", "5", "-movflags", "+faststart", tmp_path / "video.mp4")
    content = bytearray((tmp_path / "video.mp4").read_bytes())
    middle = len(content) // 2
    content[middle : middle + 2000] = b"\x55" * 2000
    (tmp_path / "video.mp4").write_bytes(content)

    finished = run(step(sessions, root), job, tmp_path / "video.mp4")

    assert finished.evidence_until_ms == 40_000


def failing_disk(*_: object) -> None:
    raise TemporaryProcessingError("The video could not be read at the moment.")


@pytest.mark.parametrize("is_damaged", [True, False], ids=["ffmpeg fails", "ffmpeg seems to succeed"])
def test_a_failing_disk_is_a_temporary_problem_and_its_pictures_are_not_trusted(
    sessions: sessionmaker[Session],
    root: Path,
    video: Path,
    job: IndexJob,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    is_damaged: bool,
) -> None:
    source = damage_the_second_half(video, tmp_path / "damaged.mp4") if is_damaged else video
    with monkeypatch.context() as patch:
        patch.setattr(real_probe(), "calculate_sha256", failing_disk)
        with pytest.raises(TemporaryProcessingError):
            run(step(sessions, root), job, source)

    if not is_damaged:
        assert times(sessions, job) == []
    run(step(sessions, root), stored(sessions, job), video)
    assert_complete(sessions, root, job)


def test_a_storage_that_cannot_be_written_is_a_temporary_problem(
    sessions: sessionmaker[Session], root: Path, video: Path, job: IndexJob
) -> None:
    root.write_text("a file is in the way")

    with pytest.raises(TemporaryProcessingError):
        run(step(sessions, root), job, video)


# --- Kinds of video --------------------------------------------------------------------------------


def moving(folder: Path) -> Path:
    source = ["-f", "lavfi", "-i", "testsrc2=size=320x180:rate=10:duration=12"]
    ffmpeg(*source, "-vf", "scroll=horizontal=0.02", "-c:v", "libx264", "-pix_fmt", "yuv420p", folder / "v.mp4")
    return folder / "v.mp4"


def still(folder: Path) -> Path:
    return make_video_of([(slide(250, 20), 12)], folder / "v.mp4")


def writing(folder: Path) -> Path:
    """A new line every second, as in a lecture with a board or in a screen recording."""
    return make_video_of([(slide(250, 20, lines=1 + number // 2), 1) for number in range(12)], folder / "v.mp4")


def flash(folder: Path) -> Path:
    """Something is shown for half a second only."""
    return make_video_of([(slide(250, 20), 6), (plain(120), 0.5), (slide(250, 20), 5.5)], folder / "v.mp4")


@pytest.mark.parametrize(
    ("make_video", "least", "most"),
    [(moving, 6, 12), (still, 3, 3), (writing, 6, 9), (flash, 5, 5)],
    ids=["moving", "still", "writing", "flash"],
)
def test_the_number_of_pictures_follows_the_content(
    sessions: sessionmaker[Session],
    root: Path,
    tmp_path: Path,
    job: IndexJob,
    make_video: Callable[[Path], Path],
    least: int,
    most: int,
) -> None:
    """Twelve seconds in three parts. None of these videos has a sound."""
    run(step(sessions, root), job, make_video(tmp_path))

    found = times(sessions, job)
    assert least <= len(found) <= most
    if make_video is flash:
        assert 6000 in found
    shutil.rmtree(root)
