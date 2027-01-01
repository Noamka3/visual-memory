"""ThumbnailMaker with the real ffmpeg, and with stand-ins that misbehave."""

import subprocess
import time
from pathlib import Path
from threading import Event, Timer
from typing import NoReturn

import pytest

from app.decoding.decoder import Decoder, DecoderUnavailableError
from app.indexing import thumbnail_maker
from app.indexing.external_program import find_required_program
from app.indexing.media_commands import ffmpeg_command
from app.indexing.picture_quality import GreyPicture
from app.indexing.thumbnail_maker import (
    GREY_FILTER,
    JPEG_FILTER,
    MAX_JPEG_BYTES,
    MIN_RUN_SECONDS,
    ThumbnailMaker,
    candidate_positions_ms,
    is_acceptable_jpeg,
)
from app.indexing.video_facts import VideoFacts
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import ProcessingStoppedError
from tests.decoders import LocalSandbox, a_decoder
from tests.indexing.media import PICTURE, SOUND, ffmpeg, make_silent_video, make_video
from tests.indexing.pictures import blurred, dimmed, make_video_of, plain, slide


def facts_of(video: Path) -> VideoFacts:
    return VideoProbe(a_decoder(), 30, 300).read(video, Event())


def make_thumbnail(video: Path) -> bytes | None:
    return ThumbnailMaker(a_decoder(), 20, 60).make(video, facts_of(video), Event())


def size_of(jpeg: bytes) -> tuple[int, int]:
    """Read by ffprobe, so that the JPEG is also proved to be readable."""
    command = ["ffprobe", "-v", "error", "-show_entries", "stream=width,height", "-of", "csv=p=0", "-"]
    width, height = subprocess.run(command, input=jpeg, capture_output=True, check=True).stdout.split(b",")
    return int(width), int(height)


def difference(jpeg: bytes, picture: GreyPicture) -> float:
    """How far the points of the two pictures are apart, on average."""
    command = ["ffmpeg", "-v", "error", "-i", "-", "-vf", "scale=out_range=full,format=gray", "-f", "rawvideo", "-"]
    points = subprocess.run(command, input=jpeg, capture_output=True, check=True).stdout
    assert len(points) == len(picture.points)
    return sum(abs(a - b) for a, b in zip(points, picture.points, strict=True)) / len(points)


# --- The choice ------------------------------------------------------------------------------------


@pytest.mark.parametrize("best", range(5))
def test_the_jpeg_is_the_sharpest_of_the_five_candidates(tmp_path: Path, best: int) -> None:
    """Ten seconds with another slide around each of the five positions. Only one of them is sharp."""
    seconds_shown = [0.7, 1.0, 2.0, 2.6, 3.7]
    sharp = [slide(paper=250, ink=20, seed=number) for number in range(5)]
    shown = [picture if number == best else blurred(picture) for number, picture in enumerate(sharp)]
    video = make_video_of(list(zip(shown, seconds_shown, strict=True)), tmp_path / "video.mp4")

    jpeg = make_thumbnail(video)

    differences = [difference(jpeg, picture) for picture in sharp]
    assert differences.index(min(differences)) == best
    assert differences[best] < 8


def test_a_dark_beginning_is_passed_over(tmp_path: Path) -> None:
    lecture = slide(paper=18, ink=235)
    fading = dimmed(lecture, 0.05)
    video = make_video_of([(plain(0), 2), (fading, 2), (lecture, 6)], tmp_path / "video.mp4")

    assert difference(make_thumbnail(video), lecture) < 8


@pytest.mark.parametrize("level", [0, 128, 255], ids=["black", "grey", "white"])
def test_a_video_that_shows_nothing_has_no_thumbnail(tmp_path: Path, level: int) -> None:
    assert make_thumbnail(make_video_of([(plain(level), 3)], tmp_path / "video.mp4")) is None


def test_a_blurred_video_still_has_a_thumbnail(tmp_path: Path) -> None:
    video = make_video_of([(blurred(slide(paper=250, ink=20)), 3)], tmp_path / "video.mp4")

    assert is_acceptable_jpeg(make_thumbnail(video))


# --- Positions -------------------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("duration_ms", "positions"),
    [
        pytest.param(3_600_000, [180_000, 360_000, 900_000, 1_800_000, 2_700_000], id="an hour"),
        pytest.param(10_000, [500, 1000, 2500, 5000, 7500], id="ten seconds: the shortest with all five"),
        pytest.param(4000, [200, 1000, 2000, 3000], id="four seconds"),
        pytest.param(1001, [50, 750], id="just over a second"),
        pytest.param(1000, [0], id="one second"),
        pytest.param(1, [0], id="a single picture"),
    ],
)
def test_a_short_video_is_not_looked_at_twice_in_the_same_place(duration_ms: int, positions: list[int]) -> None:
    assert candidate_positions_ms(duration_ms) == positions


def test_a_video_of_one_picture_has_a_thumbnail(tmp_path: Path) -> None:
    video = make_video_of([(slide(paper=250, ink=20), 0.1)], tmp_path / "video.mp4")

    assert is_acceptable_jpeg(make_thumbnail(video))


def test_sound_that_goes_on_after_the_picture_does_no_harm(tmp_path: Path) -> None:
    """The later positions have no picture."""
    long_sound = ["-f", "lavfi", "-i", "sine=duration=20"]
    ffmpeg(*PICTURE, *long_sound, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", tmp_path / "v.mp4")

    assert is_acceptable_jpeg(make_thumbnail(tmp_path / "v.mp4"))


# --- Size and shape --------------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("size", "filters", "expected"),
    [
        pytest.param("1920x1080", "null", (640, 360), id="wide"),
        pytest.param("1080x1920", "null", (640, 1138), id="upright"),
        pytest.param("200x1600", "null", (160, 1280), id="very tall"),
        pytest.param("64x48", "null", (64, 48), id="small: never enlarged"),
        pytest.param("360x288", "setsar=2", (640, 256), id="points that are not square"),
    ],
)
def test_the_jpeg_keeps_the_proportions_within_640_by_1280(
    tmp_path: Path, size: str, filters: str, expected: tuple[int, int]
) -> None:
    picture = ["-f", "lavfi", "-i", f"testsrc=size={size}:rate=5:duration=1"]
    ffmpeg(*picture, "-vf", filters, "-c:v", "libx264", "-pix_fmt", "yuv420p", tmp_path / "video.mp4")

    width, height = size_of(make_thumbnail(tmp_path / "video.mp4"))

    assert (width, height) == pytest.approx(expected, abs=2)


@pytest.mark.parametrize(
    ("sar", "expected"),
    [
        pytest.param("10/1", (640, 51), id="the widest that is believed"),
        pytest.param("11/1", (360, 288), id="wider: ignored"),
        pytest.param("1/11", (360, 288), id="narrower: ignored"),
        pytest.param("0/1", (360, 288), id="not stated"),
    ],
)
def test_an_extreme_shape_of_the_points_is_taken_for_a_mistake(
    tmp_path: Path, sar: str, expected: tuple[int, int]
) -> None:
    picture = ["-f", "lavfi", "-i", "testsrc=size=360x288:rate=5:duration=1"]
    ffmpeg(*picture, "-vf", f"setsar={sar}", "-c:v", "libx264", "-pix_fmt", "yuv420p", tmp_path / "video.mp4")

    assert size_of(make_thumbnail(tmp_path / "video.mp4")) == pytest.approx(expected, abs=1)


@pytest.mark.parametrize("chosen_filter", [GREY_FILTER, JPEG_FILTER], ids=["grey", "jpeg"])
def test_the_picture_is_never_stretched_before_it_is_made_smaller(chosen_filter: str) -> None:
    """Two resizing steps used up to 1.5 GB for a small file with a false shape of its points."""
    assert chosen_filter.count("scale=") == 1


def test_a_rotated_video_gives_an_upright_jpeg(tmp_path: Path) -> None:
    ffmpeg("-display_rotation", "90", "-i", make_video(tmp_path / "v.mp4"), "-c", "copy", tmp_path / "rotated.mp4")

    assert size_of(make_thumbnail(tmp_path / "rotated.mp4")) == (48, 64)


def test_a_cover_picture_is_not_taken_for_the_video(tmp_path: Path) -> None:
    video = make_silent_video(tmp_path / "video.mp4")
    ffmpeg("-f", "lavfi", "-i", "color=red:size=32x32", "-frames:v", "1", tmp_path / "cover.jpg")
    both = ["-map", "0", "-map", "1", "-c", "copy", "-disposition:v:1", "attached_pic"]
    ffmpeg("-i", video, "-i", tmp_path / "cover.jpg", *both, tmp_path / "with_cover.mp4")

    assert size_of(make_thumbnail(tmp_path / "with_cover.mp4")) == (64, 48)


def test_the_picture_comes_from_the_stream_that_was_checked(tmp_path: Path) -> None:
    """Left to itself, ffmpeg would take the stream marked as default, whose size nobody checked."""
    larger = ["-f", "lavfi", "-i", "testsrc=size=320x240:rate=10:duration=2"]
    both = ["-map", "0", "-map", "1", "-c:v", "libx264", "-pix_fmt", "yuv420p"]
    second_is_default = ["-disposition:v:0", "0", "-disposition:v:1", "default"]
    ffmpeg(*PICTURE, *larger, *both, *second_is_default, tmp_path / "two.mp4")

    assert size_of(make_thumbnail(tmp_path / "two.mp4")) == (64, 48)


def test_the_quality_is_lowered_until_the_jpeg_is_small_enough(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    video = make_video_of([(slide(paper=250, ink=20), 1)], tmp_path / "video.mp4")
    at_best_quality = len(make_thumbnail(video))

    monkeypatch.setattr(thumbnail_maker, "MAX_JPEG_BYTES", at_best_quality - 1)
    smaller = make_thumbnail(video)
    assert smaller is not None
    assert len(smaller) < at_best_quality

    monkeypatch.setattr(thumbnail_maker, "MAX_JPEG_BYTES", 500)
    assert make_thumbnail(video) is None


# The beginning of a JPEG, up to its height and width: 13 bytes.
START_OF_64_X_48 = b"\xff\xd8\xff\xc0\x00\x0b\x08" + (48).to_bytes(2) + (64).to_bytes(2) + b"\x01\x01"


@pytest.mark.parametrize(
    ("content", "is_acceptable"),
    [
        (START_OF_64_X_48 + bytes(MAX_JPEG_BYTES - 15) + b"\xff\xd9", True),
        (START_OF_64_X_48 + bytes(MAX_JPEG_BYTES - 14) + b"\xff\xd9", False),
        (b"\xff\xd8\xff" + bytes(100) + b"\xff\xd9", False),
        (b"\xff\xd8\xff cut off", False),
        (b"<html></html>", False),
        (b"", False),
    ],
)
def test_what_counts_as_an_acceptable_jpeg(content: bytes, is_acceptable: bool) -> None:
    assert is_acceptable_jpeg(content) == is_acceptable


# --- Failures --------------------------------------------------------------------------------------


def maker_that_runs(script: str, folder: Path, run_timeout: float = 5, max_seconds: float = 20) -> ThumbnailMaker:
    program = folder / "ffmpeg"
    program.write_text(f'#!/bin/sh\necho "$*" >> "{folder}/runs"\n{script}\n')
    program.chmod(0o755)
    return ThumbnailMaker(a_decoder(ffmpeg=str(program)), run_timeout, max_seconds)


@pytest.fixture
def video(tmp_path: Path) -> Path:
    return make_video_of([(slide(paper=250, ink=20), 10)], tmp_path / "video.mp4")


@pytest.mark.parametrize(
    "script",
    [
        pytest.param("exit 1", id="ffmpeg fails"),
        pytest.param("kill -9 $$", id="ffmpeg is killed"),
        pytest.param("echo rubbish", id="no picture"),
        pytest.param("while :; do echo xxxxxxxxxxxxxxxxxxxxxxxxxxxxxx; done", id="endless output"),
    ],
)
def test_a_failing_ffmpeg_means_no_thumbnail_and_no_error(tmp_path: Path, video: Path, script: str) -> None:
    assert maker_that_runs(script, tmp_path).make(video, facts_of(video), Event()) is None


def test_a_decoder_that_cannot_start_does_not_cost_the_thumbnail(tmp_path: Path, video: Path) -> None:
    """It says nothing about the video, so the whole job is tried again."""

    class NoDocker(LocalSandbox):
        def prepare(self, *_: object) -> NoReturn:
            raise DecoderUnavailableError

    with pytest.raises(DecoderUnavailableError):
        ThumbnailMaker(Decoder(NoDocker()), 5, 20).make(video, facts_of(video), Event())


def test_a_decoder_that_would_have_no_time_to_begin_is_not_started(tmp_path: Path, video: Path) -> None:
    """It would look like a Docker that does not answer, which never counts as an attempt."""
    maker = maker_that_runs("exit 1", tmp_path, run_timeout=5, max_seconds=5 + MIN_RUN_SECONDS / 2)

    assert maker.make(video, facts_of(video), Event()) is None

    assert not (tmp_path / "runs").exists()


def test_one_candidate_that_hangs_does_not_cost_the_thumbnail(tmp_path: Path, video: Path) -> None:
    script = f'case "$*" in *"-ss 0.500"*) exec /bin/sleep 60 ;; esac\nexec {find_required_program("ffmpeg")} "$@"'

    assert is_acceptable_jpeg(maker_that_runs(script, tmp_path, run_timeout=1).make(video, facts_of(video), Event()))


def test_all_runs_together_have_a_time_limit(tmp_path: Path, video: Path) -> None:
    facts = facts_of(video)
    maker = maker_that_runs("exec /bin/sleep 60", tmp_path, run_timeout=3, max_seconds=8.5)
    began = time.monotonic()

    assert maker.make(video, facts, Event()) is None

    assert time.monotonic() - began < 8
    assert len((tmp_path / "runs").read_text().splitlines()) == 2, "the other three candidates got no time"


def test_slow_candidates_leave_enough_time_for_the_jpeg(tmp_path: Path, video: Path) -> None:
    real_ffmpeg = find_required_program("ffmpeg")
    script = f'case "$*" in *pgm*) /bin/sleep 1 ;; esac\nexec {real_ffmpeg} "$@"'
    maker = maker_that_runs(script, tmp_path, run_timeout=4, max_seconds=8)

    assert is_acceptable_jpeg(maker.make(video, facts_of(video), Event()))


def test_a_shutdown_is_passed_on(tmp_path: Path, video: Path) -> None:
    facts = facts_of(video)
    stop_requested = Event()
    Timer(0.3, stop_requested.set).start()
    began = time.monotonic()

    with pytest.raises(ProcessingStoppedError):
        maker_that_runs("exec /bin/sleep 60", tmp_path).make(video, facts, stop_requested)
    assert time.monotonic() - began < 3


def test_damage_at_the_end_costs_only_the_candidates_there(tmp_path: Path) -> None:
    # The description of an MP4 is normally at its end. It is moved, so that the damage hits only pictures.
    ten_seconds = ["-f", "lavfi", "-i", "testsrc=size=320x180:rate=10:duration=10"]
    ffmpeg(*ten_seconds, "-c:v", "libx264", "-g", "10", "-movflags", "+faststart", tmp_path / "video.mp4")
    content = (tmp_path / "video.mp4").read_bytes()
    intact_part = len(content) // 2
    (tmp_path / "damaged.mp4").write_bytes(content[:intact_part] + bytes(len(content) - intact_part))

    assert is_acceptable_jpeg(make_thumbnail(tmp_path / "damaged.mp4"))


def test_every_run_is_restricted_to_local_files_and_leaves_no_file_behind(tmp_path: Path, video: Path) -> None:
    maker = maker_that_runs(f'exec {find_required_program("ffmpeg")} "$@"', tmp_path)
    before = set(tmp_path.iterdir())

    maker.make(video, facts_of(video), Event())

    runs = (tmp_path / "runs").read_text().splitlines()
    assert len(runs) == 6, "five candidates and one JPEG"
    restrictions = ffmpeg_command(video, [], []).before_the_video
    for run in runs:
        assert " ".join(restrictions) in run
    assert set(tmp_path.iterdir()) - before == {tmp_path / "runs"}


def test_a_picture_that_grows_beyond_the_limit_is_not_decoded(tmp_path: Path) -> None:
    """The file states 320 x 240. Its last second is 8704 x 4352, which takes more than a gigabyte."""
    vp9 = ["-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-pix_fmt", "yuv420p"]
    ffmpeg("-f", "lavfi", "-i", "testsrc=size=320x240:rate=2:duration=1", *vp9, tmp_path / "small.webm")
    ffmpeg("-f", "lavfi", "-i", "testsrc=size=8704x4352:rate=2:duration=1", *vp9, tmp_path / "large.webm")
    (tmp_path / "list.txt").write_text("file small.webm\nfile large.webm\n")
    ffmpeg("-f", "concat", "-i", tmp_path / "list.txt", "-c", "copy", tmp_path / "grows.webm")
    grows = tmp_path / "grows.webm"

    command = ffmpeg_command(grows, ["-ss", "1"], ["-frames:v", "1", "-f", "image2pipe", "-"])
    restricted = ["ffmpeg", *command.arguments(str(grows))]
    limit = restricted.index("-max_pixels")
    without_the_limit = restricted[:limit] + restricted[limit + 2 :]

    def picture_from(command: list[str]) -> bytes:
        return subprocess.run(command, capture_output=True, timeout=60, check=False).stdout

    assert (facts_of(grows).width, facts_of(grows).height) == (320, 240)
    assert picture_from(without_the_limit) != b""
    assert picture_from(restricted) == b""


@pytest.mark.parametrize(("ending", "codec"), [("mp4", "libx264"), ("webm", "libvpx-vp9")])
def test_a_picture_that_is_just_small_enough_gets_a_thumbnail(tmp_path: Path, ending: str, codec: str) -> None:
    """5948 x 5948 is accepted. Decoders make 5952 x 5952 of it, which is more than the largest accepted size."""
    video = tmp_path / f"square.{ending}"
    fast = ["-preset", "ultrafast"] if codec == "libx264" else ["-deadline", "realtime", "-cpu-used", "8"]
    source = "testsrc2=size=5948x5948:rate=1:duration=1"
    ffmpeg("-f", "lavfi", "-i", source, "-c:v", codec, *fast, "-pix_fmt", "yuv420p", video)

    assert make_thumbnail(video) is not None


def test_a_file_without_the_expected_stream_means_no_thumbnail(tmp_path: Path) -> None:
    ffmpeg(*SOUND, "-c:a", "aac", tmp_path / "sound.mp4")
    facts = facts_of(make_silent_video(tmp_path / "video.mp4"))

    maker = ThumbnailMaker(a_decoder(), 20, 60)
    assert maker.make(tmp_path / "sound.mp4", facts, Event()) is None
