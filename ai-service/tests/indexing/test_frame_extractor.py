"""FrameExtractor with the real ffmpeg: which pictures come out, and with which times."""

import subprocess
from itertools import pairwise
from pathlib import Path
from threading import Event

import pytest

from app.decoding.decoder import Decoder
from app.indexing.external_program import no_check
from app.indexing.frame_extractor import DifferentPictures, ExtractionError, FrameExtractor
from app.indexing.jpeg import read_jpeg_size
from app.indexing.picture_quality import GreyPicture
from app.indexing.video_facts import VideoFacts
from app.indexing.video_probe import VideoProbe
from tests.decoders import LocalSandbox, a_decoder
from tests.indexing.media import ffmpeg, make_video_with_times
from tests.indexing.pictures import HEIGHT, WIDTH, make_video_of, plain, slide

# Picture n of ten in a second has the grey level 16 + 3.6n, so a picture tells its own number.
NUMBERED = ["-f", "lavfi", "-i", "nullsrc=s=64x64:r=10:d=6,geq=lum='16+N*3.6':cb=128:cr=128,format=yuv420p"]
TONE = ["-f", "lavfi", "-i", "sine=d=6"]
MP4 = ["-c:v", "libx264", "-qp", "4", "-bf", "2", "-c:a", "aac"]
WEBM = ["-c:v", "libvpx", "-crf", "4", "-b:v", "4M", "-c:a", "libopus"]


def facts_of(video: Path) -> VideoFacts:
    return VideoProbe(a_decoder(), 30, 300).read(video, Event())


def extract(
    video: Path, directory: Path, part: tuple[int, int] | None = None, look_ms: int = 500, max_side: int = 1280
) -> DifferentPictures:
    facts = facts_of(video)
    directory.mkdir(exist_ok=True)
    extractor = FrameExtractor(a_decoder(), look_ms, max_side)
    return extractor.extract(
        video,
        facts,
        part or (facts.start_ms, facts.duration_ms),
        facts.start_ms,
        directory,
        10**9,
        60,
        Event(),
        no_check,
    )


def number_shown(picture: Path) -> int:
    command = [
        "ffmpeg",
        "-v",
        "error",
        "-i",
        str(picture),
        "-vf",
        "scale=1:1:flags=area,format=gray",
        "-f",
        "rawvideo",
        "-",
    ]
    level = subprocess.run(command, capture_output=True, check=True).stdout[0]
    limited_range = level / 255 * 219 + 16
    return round((limited_range - 16) / 3.6)


# --- The clock -------------------------------------------------------------------------------------


@pytest.mark.parametrize("first_time", [0, 0.0004, 0.4004, 0.5])
@pytest.mark.parametrize("shift", [-0.0006, -0.0004, 0, 0.0004])
def test_a_picture_right_at_the_border_of_two_parts_is_in_exactly_one_of_them(
    tmp_path: Path, first_time: float, shift: float
) -> None:
    """ffmpeg cuts at the exact time of the file, and the parts are given in whole milliseconds."""
    video = make_video_with_times(tmp_path / "v.mp4", [first_time, 1, 2, 3 + shift, 4, 5])
    facts = facts_of(video)
    whole = extract(video, tmp_path / "whole")

    before = extract(video, tmp_path / "before", (facts.start_ms, 3000))
    after = extract(video, tmp_path / "after", (3000, facts.duration_ms))

    assert len(whole.files) == 6
    assert [*before.files, *after.files] == list(whole.files)


def test_a_part_begins_with_a_picture_although_the_same_one_was_shown_right_before(tmp_path: Path) -> None:
    """The picture at 2.999 s is read too. It must not make the one at 3 s look like a repetition."""
    video = make_video_with_times(tmp_path / "v.mp4", [0, 1, 2, 2.999, 3, 4, 5], picture="smptebars")

    after = extract(video, tmp_path / "after", (3000, 6000))

    assert list(after.files) == [3000]


@pytest.mark.parametrize("ending", ["mp4", "webm"])
@pytest.mark.parametrize(
    ("name", "first_picture_ms", "end_ms"),
    [("plain", 0, 6000), ("late", 7300, 13_300), ("picture_later", 1000, 7000), ("sound_later", 0, 7000)],
)
def test_every_picture_has_the_time_at_which_the_player_shows_it(
    tmp_path: Path, ending: str, name: str, first_picture_ms: int, end_ms: int
) -> None:
    """Chrome was asked which picture it shows at which time, for files like these (docs/TESTING.md)."""
    plain_video, video = tmp_path / f"plain.{ending}", tmp_path / f"video.{ending}"
    ffmpeg(*NUMBERED, *TONE, *(MP4 if ending == "mp4" else WEBM), plain_video)
    one_later = ["-i", plain_video, "-itsoffset", "1", "-i", plain_video, "-c", "copy"]
    arguments = {
        "plain": ["-i", plain_video, "-c", "copy"],
        "late": ["-i", plain_video, "-c", "copy", "-output_ts_offset", "7.3"],
        "picture_later": [*one_later, "-map", "1:v", "-map", "0:a"],
        "sound_later": [*one_later, "-map", "0:v", "-map", "1:a"],
    }[name]
    ffmpeg(*arguments, video)

    pictures = extract(video, tmp_path / "out")

    assert facts_of(video).duration_ms == pytest.approx(end_ms, abs=50)
    assert min(pictures.files) == pytest.approx(first_picture_ms, abs=10)
    for time_ms, file in pictures.files.items():
        assert number_shown(file) == round((time_ms - first_picture_ms) / 100)


def test_a_negative_start_is_cut_off_as_in_the_player(tmp_path: Path) -> None:
    ffmpeg(*NUMBERED, *TONE, *MP4, tmp_path / "plain.mp4")
    before_zero = ["-output_ts_offset", "-0.5", "-avoid_negative_ts", "disabled"]
    ffmpeg("-i", tmp_path / "plain.mp4", "-c", "copy", *before_zero, tmp_path / "video.mp4")

    pictures = extract(tmp_path / "video.mp4", tmp_path / "out")

    assert number_shown(pictures.files[0]) == 5
    assert facts_of(tmp_path / "video.mp4").duration_ms == pytest.approx(5500, abs=50)


def test_uneven_picture_times_are_kept_and_parts_give_the_same_as_the_whole(tmp_path: Path) -> None:
    uneven = ["-vf", "select='not(eq(mod(n,3),1))'", "-fps_mode", "vfr", "-c:v", "libx264", "-qp", "4"]
    ffmpeg(*NUMBERED, *uneven, tmp_path / "video.mp4")
    video = tmp_path / "video.mp4"

    whole = extract(video, tmp_path / "whole")
    first, second = extract(video, tmp_path / "a", (0, 3000)), extract(video, tmp_path / "b", (3000, 6000))

    assert list(whole.files) == [0, 500, 1100, 1500, 2000, 2600, 3000, 3500, 4100, 4500, 5000, 5600]
    assert [*first.files, *second.files] == list(whole.files)
    assert [number_shown(file) for file in whole.files.values()] == [time_ms // 100 for time_ms in whole.files]


# --- What counts as a difference -------------------------------------------------------------------


def changed(before: GreyPicture, after: GreyPicture, folder: Path) -> bool:
    video = make_video_of([(before, 3), (after, 3)], folder / "video.mp4")
    return len(extract(video, folder / "out").files) == 2


def with_mark(picture: GreyPicture, left: int, top: int, size: int, level: int) -> GreyPicture:
    points = bytearray(picture.points)
    for row in range(top, top + size):
        points[row * WIDTH + left : row * WIDTH + left + size] = bytes([level]) * size
    return GreyPicture(WIDTH, HEIGHT, bytes(points))


@pytest.mark.parametrize(("paper", "ink"), [(250, 20), (18, 235)], ids=["bright slide", "dark slide"])
def test_one_new_line_on_a_slide_is_a_difference(tmp_path: Path, paper: int, ink: int) -> None:
    assert changed(slide(paper, ink, lines=5), slide(paper, ink, lines=6), tmp_path)


def test_a_small_mark_is_a_difference(tmp_path: Path) -> None:
    before = slide(250, 20)

    assert changed(before, with_mark(before, left=200, top=172, size=5, level=60), tmp_path)


def test_the_same_slide_is_no_difference_although_it_is_compressed(tmp_path: Path) -> None:
    assert not changed(slide(250, 20), slide(250, 20), tmp_path)


def test_without_any_change_the_picture_is_repeated_every_thirty_seconds(tmp_path: Path) -> None:
    video = make_video_of([(slide(250, 20), 70)], tmp_path / "video.mp4")

    times = list(extract(video, tmp_path / "out").files)

    assert len(times) == 3
    assert all(30_000 <= later - earlier <= 30_500 for earlier, later in pairwise(times))


def test_cuts_are_reported_and_small_changes_are_not(tmp_path: Path) -> None:
    scenes = [(slide(250, 20, lines=5), 2), (slide(250, 20, lines=6), 2), (plain(30), 2), (slide(200, 0, seed=9), 2)]
    video = make_video_of(scenes, tmp_path / "video.mp4")

    pictures = extract(video, tmp_path / "out")

    assert list(pictures.files) == [0, 2000, 4000, 6000]
    assert pictures.cuts_ms == {0, 4000, 6000}


# --- Size and failures -----------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("size", "expected"), [("1920x1080", (1280, 720)), ("1080x1920", (720, 1280)), ("64x48", (64, 48))]
)
def test_both_sides_are_limited_and_small_pictures_are_not_enlarged(
    tmp_path: Path, size: str, expected: tuple[int, int]
) -> None:
    source = ["-f", "lavfi", "-i", f"testsrc=size={size}:rate=2:duration=1"]
    ffmpeg(*source, "-c:v", "libx264", "-pix_fmt", "yuv420p", tmp_path / "video.mp4")

    pictures = extract(tmp_path / "video.mp4", tmp_path / "out")

    assert {read_jpeg_size(file.read_bytes()) for file in pictures.files.values()} == {expected}


def test_a_part_without_a_picture_is_empty_and_no_failure(tmp_path: Path) -> None:
    """The sound can go on after the last picture."""
    long_sound = ["-f", "lavfi", "-i", "sine=d=20"]
    ffmpeg(*NUMBERED, *long_sound, *MP4, tmp_path / "video.mp4")

    assert extract(tmp_path / "video.mp4", tmp_path / "out", (10_000, 20_000)).files == {}


def test_what_ffmpeg_could_not_decode_is_not_reported_as_seen(tmp_path: Path) -> None:
    """Version 9.1 fails for this file, and version 6.1 reports a success with most pictures missing."""
    source = ["-f", "lavfi", "-i", "testsrc2=size=320x180:rate=10:duration=20"]
    ffmpeg(*source, "-c:v", "libx264", "-g", "10", "-movflags", "+faststart", tmp_path / "video.mp4")
    content = (tmp_path / "video.mp4").read_bytes()
    intact = len(content) // 4
    (tmp_path / "damaged.mp4").write_bytes(content[:intact] + b"\x55" * (len(content) - intact))

    assert extract(tmp_path / "video.mp4", tmp_path / "all").seconds_seen == set(range(20))
    try:
        seen = extract(tmp_path / "damaged.mp4", tmp_path / "out").seconds_seen
    except ExtractionError:
        return
    assert len(seen) < 10


def test_the_decoder_is_part_of_what_decides_about_the_pictures() -> None:
    """With another one, evidence that was begun starts anew."""
    here, elsewhere = LocalSandbox(), LocalSandbox()
    elsewhere.identity = "another ffmpeg"

    descriptions = {FrameExtractor(Decoder(sandbox), 500, 1280).description for sandbox in (here, elsewhere)}

    assert len(descriptions) == 2
