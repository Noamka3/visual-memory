"""VideoProbe with a stand-in for ffprobe, for answers that no real file gives reliably."""

import contextlib
import errno
import json
import time
from pathlib import Path
from threading import Event, Timer

import pytest

from app.decoding.decoder import DECODER_CRASHED
from app.indexing import video_probe
from app.indexing.media_commands import (
    FFPROBE_DECODERS,
    MAX_DECODED_PIXELS,
    MAX_LISTED_STREAMS,
    MAX_STREAMS,
    ffprobe_command,
)
from app.indexing.video_facts import MAX_DURATION_MS, PICTURE_TOO_LARGE
from app.indexing.video_probe import (
    DAMAGED,
    MAX_ANSWER_BYTES,
    NOT_READABLE_NOW,
    NOT_SUPPORTED,
    TOO_MANY_STREAMS,
    VideoProbe,
    scan_timeout_seconds,
)
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from tests.decoders import a_decoder

TWELVE_HOURS = MAX_DURATION_MS // 1000


@pytest.fixture
def video(tmp_path: Path) -> Path:
    path = tmp_path / "video.mp4"
    path.write_bytes(b"not read by the stand-in")
    return path


def probe_that_runs(script: str, folder: Path, timeout_seconds: float = 20) -> VideoProbe:
    program = folder / "ffprobe"
    program.write_text(f"#!/bin/sh\n{script}\n")
    program.chmod(0o755)
    return VideoProbe(a_decoder(ffprobe=str(program)), timeout_seconds, 300)


def ffprobe_restrictions() -> str:
    return " ".join(ffprobe_command(Path("video"), []).before_the_video)


def probe_that_answers(answer: dict, folder: Path, packets: str = "") -> VideoProbe:
    """The first run of ffprobe asks for the facts, a second one for the packets."""
    (folder / "answer.json").write_text(json.dumps(answer))
    (folder / "packets.csv").write_text(packets)
    return probe_that_runs(
        f'case "$*" in *packet=*) f=packets.csv;; *) f=answer.json;; esac; /bin/cat "{folder}/$f"', folder
    )


def answer(file_duration: str | None = "10.0", **changes: object) -> dict:
    """An answer of ffprobe about one picture stream, with the given values of that stream changed."""
    picture = {"index": 0, "codec_type": "video", "codec_name": "h264", "width": 640, "height": 480}
    return {"streams": [{**picture, **changes}], "format": {} if file_duration is None else {"duration": file_duration}}


def test_every_run_of_ffprobe_is_restricted_to_local_files_of_the_two_formats(video: Path, tmp_path: Path) -> None:
    (tmp_path / "answer.json").write_text(json.dumps(answer(None)))
    script = f"""
    echo "$*" >> "{tmp_path}/commands"
    case "$*" in *packet=*) echo 0,0,1 ;; *) /bin/cat "{tmp_path}/answer.json" ;; esac
    """

    probe_that_runs(script, tmp_path).read(video, Event())

    commands = (tmp_path / "commands").read_text().splitlines()
    assert len(commands) == 2
    for command in commands:
        assert f"{ffprobe_restrictions()} " in command
        assert command.endswith(f"-i file:{video}")


REFUSED_DECODER = f"[bmp @ 0x1] Codec (bmp) not on whitelist '{','.join(FFPROBE_DECODERS)}'"
REFUSED_STREAM = (
    f"[mov @ 0x1] Number of streams exceeds max_streams parameter ({MAX_LISTED_STREAMS}), "
    "see the documentation if you wish to increase it"
)
REFUSED_PICTURE = (
    f"[h264 @ 0x1] [IMGUTILS @ 0x2] Picture size 9000x9000 exceeds specified max pixel count {MAX_DECODED_PIXELS}, "
    "see the documentation if you wish to increase it"
)
NO_MEMORY_ANSWER = json.dumps({"error": {"code": -errno.ENOMEM}})


def ffprobe_that_says(answer: str, error_text: str, end: str) -> str:
    """The script of a stand-in that also counts how often it was started."""
    return f"""echo >> "$0.runs"; printf '%s' '{answer}'; cat >&2 <<'TEXT'\n{error_text}\nTEXT\n{end}"""


@pytest.mark.parametrize(
    ("answer", "error_text", "reason"),
    [
        ("{", REFUSED_DECODER, NOT_SUPPORTED),
        ("{", REFUSED_PICTURE, PICTURE_TOO_LARGE),
        (json.dumps(answer(width=0, height=0)), REFUSED_PICTURE, PICTURE_TOO_LARGE),
        (NO_MEMORY_ANSWER, REFUSED_STREAM, TOO_MANY_STREAMS),
    ],
)
def test_a_refused_file_fails_for_good_after_a_single_look(
    video: Path, tmp_path: Path, answer: str, error_text: str, reason: str
) -> None:
    probe = probe_that_runs(ffprobe_that_says(answer, error_text, "exit 1"), tmp_path)

    with pytest.raises(ProcessingError, match=reason):
        probe.read(video, Event())

    assert (tmp_path / "ffprobe.runs").read_text() == "\n"


@pytest.mark.parametrize(
    ("answer", "error_text", "end", "reason"),
    [
        ("{", "[bmp @ 0x1] Codec (bmp) not on whitelist", "exit 1", NOT_READABLE_NOW),
        ("{", "Cannot allocate memory", "exit 1", NOT_READABLE_NOW),
        ("{", REFUSED_DECODER, "kill -9 $$", DECODER_CRASHED),
        ("{", REFUSED_PICTURE, "kill -9 $$", DECODER_CRASHED),
        (NO_MEMORY_ANSWER, "Cannot allocate memory", "exit 1", NOT_READABLE_NOW),
        (NO_MEMORY_ANSWER, REFUSED_STREAM, "kill -9 $$", DECODER_CRASHED),
    ],
    ids=[
        *["only similar", "no memory", "refused and killed", "too large and killed"],
        *["no memory for the streams", "too many and killed"],
    ],
)
def test_a_problem_of_the_computer_stays_temporary(
    video: Path, tmp_path: Path, answer: str, error_text: str, end: str, reason: str
) -> None:
    probe = probe_that_runs(ffprobe_that_says(answer, error_text, end), tmp_path)

    with pytest.raises(TemporaryProcessingError, match=reason):
        probe.read(video, Event())


def test_an_error_text_does_not_matter_if_ffprobe_could_answer(video: Path, tmp_path: Path) -> None:
    every_refusal = f"{REFUSED_DECODER}\n{REFUSED_PICTURE}\n{REFUSED_STREAM}"
    script = ffprobe_that_says(json.dumps(answer()), every_refusal, "exit 0")

    assert probe_that_runs(script, tmp_path).read(video, Event()).duration_ms == 10_000


def test_one_stream_more_than_accepted_is_refused_and_not_left_out(video: Path, tmp_path: Path) -> None:
    streams = [{"index": index, "codec_type": "data"} for index in range(1, MAX_STREAMS)]
    enough = answer()
    enough["streams"] += streams
    too_many = answer()
    too_many["streams"] += [*streams, {"index": MAX_STREAMS, "codec_type": "data"}]

    assert probe_that_answers(enough, tmp_path).read(video, Event()).duration_ms == 10_000
    with pytest.raises(ProcessingError, match=TOO_MANY_STREAMS):
        probe_that_answers(too_many, tmp_path).read(video, Event())


@pytest.mark.parametrize("codec", ["mjpeg", "png", "mpeg4", "unknown"])
def test_a_cover_format_is_not_accepted_as_the_video_itself(video: Path, tmp_path: Path, codec: str) -> None:
    with pytest.raises(ProcessingError, match=NOT_SUPPORTED):
        probe_that_answers(answer(codec_name=codec), tmp_path).read(video, Event())


def test_missing_optional_facts_do_not_make_a_video_invalid(video: Path, tmp_path: Path) -> None:
    facts = probe_that_answers(answer(codec_name=None), tmp_path).read(video, Event())

    assert (facts.duration_ms, facts.width, facts.height, facts.rotation) == (10_000, 640, 480, 0)
    assert (facts.average_frame_rate, facts.nominal_frame_rate, facts.codec, facts.language) == (None,) * 4


@pytest.mark.parametrize(
    "changes",
    [
        {"avg_frame_rate": "0/0", "r_frame_rate": "10/0"},
        {"avg_frame_rate": "abc", "r_frame_rate": "-5/1"},
        {"side_data_list": [{"rotation": 45}, {"rotation": "x"}, {}]},
        {"tags": {"language": "und"}},
        {"tags": {"language": "<script>alert(1)</script>"}},
        {"tags": {"language": "x" * 1000}},
    ],
)
def test_optional_facts_that_make_no_sense_are_dropped(video: Path, tmp_path: Path, changes: dict) -> None:
    facts = probe_that_answers(answer(**changes), tmp_path).read(video, Event())

    assert (facts.average_frame_rate, facts.nominal_frame_rate, facts.rotation, facts.language) == (None, None, 0, None)


def test_a_varying_frame_rate_shows_in_the_two_rates(video: Path, tmp_path: Path) -> None:
    rates = {"avg_frame_rate": "24000/1001", "r_frame_rate": "60/1"}

    facts = probe_that_answers(answer(**rates), tmp_path).read(video, Event())

    assert facts.average_frame_rate == pytest.approx(23.976, abs=0.001)
    assert facts.nominal_frame_rate == 60


@pytest.mark.parametrize("size", [{"width": 0}, {"height": -1}, {"width": None}, {"height": "480"}])
def test_a_video_without_a_picture_size_is_refused(video: Path, tmp_path: Path, size: dict) -> None:
    with pytest.raises(ProcessingError, match=DAMAGED):
        probe_that_answers(answer(**size), tmp_path).read(video, Event())


@pytest.mark.parametrize(
    ("width", "height", "is_accepted"),
    [
        (8192, 4320, True),
        (4320, 8192, True),
        (8192, 4321, False),
        (8192, 1, True),
        (8193, 1, False),
        (1, 8193, False),
        (8192, 8192, False),
    ],
)
def test_the_limits_of_the_picture_size(
    video: Path, tmp_path: Path, width: int, height: int, is_accepted: bool
) -> None:
    probe = probe_that_answers(answer(width=width, height=height), tmp_path)
    if is_accepted:
        assert probe.read(video, Event()).width == width
        return
    with pytest.raises(ProcessingError, match="too large"):
        probe.read(video, Event())


@pytest.mark.parametrize("unusable", [None, "N/A", "nan", "inf", "-5", "0", "abc"])
def test_without_a_usable_stated_duration_the_packets_are_scanned(
    video: Path, tmp_path: Path, unusable: str | None
) -> None:
    probe = probe_that_answers(answer(unusable, duration=unusable), tmp_path, packets="0,0.0,1.0\n0,2.0,1.0\n")

    assert probe.read(video, Event()).duration_ms == 3000


def test_the_duration_of_a_stream_is_used_before_a_scan(video: Path, tmp_path: Path) -> None:
    assert probe_that_answers(answer(None, duration="7.5"), tmp_path).read(video, Event()).duration_ms == 7500


@pytest.mark.parametrize("is_scanned", [False, True], ids=["stated", "scanned"])
@pytest.mark.parametrize(("seconds", "is_accepted"), [(TWELVE_HOURS, True), (TWELVE_HOURS + 0.001, False)])
def test_the_twelve_hours_hold_however_the_duration_is_found(
    video: Path, tmp_path: Path, seconds: float, is_accepted: bool, is_scanned: bool
) -> None:
    stated = None if is_scanned else str(seconds)
    probe = probe_that_answers(answer(stated), tmp_path, packets=f"0,0,{seconds}\n")
    if is_accepted:
        assert probe.read(video, Event()).duration_ms == MAX_DURATION_MS
        return
    with pytest.raises(ProcessingError, match="longer than 12 hours"):
        probe.read(video, Event())


@pytest.mark.parametrize("script", ["echo not json", "echo", "printf '{\"streams\": ['", "exit 1", "exit 127"])
def test_without_a_proper_answer_ffprobe_is_the_problem_and_not_the_video(
    video: Path, tmp_path: Path, script: str
) -> None:
    """For example 127, when the system could not load it for lack of memory."""
    with pytest.raises(TemporaryProcessingError):
        probe_that_runs(script, tmp_path).read(video, Event())


def test_an_answer_that_is_too_large_is_refused_while_it_is_read(video: Path, tmp_path: Path) -> None:
    endless = probe_that_runs(
        "while :; do echo 'xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx'; done", tmp_path
    )
    with pytest.raises(ProcessingError, match=DAMAGED):
        endless.read(video, Event())

    padding = " " * (MAX_ANSWER_BYTES - len(json.dumps(answer())))
    (tmp_path / "large.json").write_text(json.dumps(answer()) + padding)
    just_small_enough = probe_that_runs(f'/bin/cat "{tmp_path}/large.json"', tmp_path)
    assert just_small_enough.read(video, Event()).width == 640


@pytest.mark.parametrize("code", [-errno.EIO, -errno.ENOMEM, -errno.EACCES])
def test_a_problem_of_the_system_is_temporary(video: Path, tmp_path: Path, code: int) -> None:
    script = f"""echo '{{"error": {{"code": {code}, "string": "PRIVATE"}}}}'; exit 1"""

    with pytest.raises(TemporaryProcessingError) as problem:
        probe_that_runs(script, tmp_path).read(video, Event())
    assert str(problem.value) == NOT_READABLE_NOW


DAMAGED_ANSWER = {"error": {"code": -1094995529, "string": "Invalid data found when processing input"}}


@pytest.mark.parametrize(
    "ffprobe_answer",
    [
        pytest.param(DAMAGED_ANSWER, id="damaged"),
        pytest.param({"streams": [], "format": {}}, id="no video"),
        pytest.param(answer(None), id="a scan that seems to succeed"),
    ],
)
def test_the_video_is_not_blamed_when_the_disk_fails(video: Path, tmp_path: Path, ffprobe_answer: dict) -> None:
    """ffprobe gives these answers too when the disk fails in the middle of the file."""
    unreadable = tmp_path / "unreadable.mp4"
    unreadable.mkdir()  # reading a directory fails, also for the administrator
    probe = probe_that_answers(ffprobe_answer, tmp_path, packets="0,0,1\n")

    with pytest.raises(TemporaryProcessingError):
        probe.read(unreadable, Event())


@pytest.fixture
def full_reads(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    """A file with one line for each time the whole video was read."""
    log = tmp_path / "full-reads"
    log.touch()
    counting_cat = tmp_path / "cat"
    counting_cat.write_text(f'#!/bin/sh\necho read >> "{log}"\nexec /bin/cat "$1"\n')
    counting_cat.chmod(0o755)
    monkeypatch.setattr(video_probe, "CAT", str(counting_cat))
    return log


@pytest.mark.parametrize(
    ("ffprobe_answer", "packets", "expected_reads"),
    [
        pytest.param(answer(), "", 0, id="an ordinary video"),
        pytest.param(answer(str(TWELVE_HOURS + 1)), "", 0, id="too long"),
        pytest.param(answer(width=9000), "", 0, id="picture too large"),
        pytest.param({"error": {"code": -errno.EIO}}, "", 0, id="known to be the disk"),
        pytest.param(DAMAGED_ANSWER, "", 1, id="damaged"),
        pytest.param({"streams": []}, "", 1, id="no video"),
        pytest.param(answer(None), "0,0,1\n", 1, id="a scan"),
        pytest.param(answer(None), "", 1, id="a scan that finds no duration"),
        pytest.param(answer(None), f"0,0,{TWELVE_HOURS + 1}\n", 0, id="a scan of a video that is too long"),
    ],
)
def test_the_whole_file_is_read_only_when_the_disk_is_in_doubt(
    video: Path, tmp_path: Path, full_reads: Path, ffprobe_answer: dict, packets: str, expected_reads: int
) -> None:
    with contextlib.suppress(ProcessingError, TemporaryProcessingError):
        probe_that_answers(ffprobe_answer, tmp_path, packets).read(video, Event())

    assert len(full_reads.read_text().splitlines()) == expected_reads


@pytest.fixture
def stalled_disk(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    stalled_cat = tmp_path / "cat"
    stalled_cat.write_text("#!/bin/sh\nexec /bin/sleep 60\n")
    stalled_cat.chmod(0o755)
    monkeypatch.setattr(video_probe, "CAT", str(stalled_cat))


@pytest.mark.parametrize("script", [f"echo '{json.dumps(DAMAGED_ANSWER)}'", "exec /bin/sleep 60"])
def test_a_disk_that_hangs_is_a_temporary_problem(video: Path, tmp_path: Path, stalled_disk: None, script: str) -> None:
    probe_that_runs(script, tmp_path)
    probe = VideoProbe(a_decoder(ffprobe=str(tmp_path / "ffprobe")), timeout_seconds=0.3, max_scan_seconds=0.3)

    with pytest.raises(TemporaryProcessingError):
        probe.read(video, Event())


def test_a_shutdown_ends_the_reading_of_the_whole_file(video: Path, tmp_path: Path, stalled_disk: None) -> None:
    stop_requested = Event()
    Timer(0.3, stop_requested.set).start()
    began = time.monotonic()

    with pytest.raises(ProcessingStoppedError):
        probe_that_answers(DAMAGED_ANSWER, tmp_path).read(video, stop_requested)
    assert time.monotonic() - began < 3


def test_a_scan_has_its_own_time_limit(video: Path, tmp_path: Path) -> None:
    (tmp_path / "answer.json").write_text(json.dumps(answer(None)))
    script = f'case "$*" in *packet=*) exec /bin/sleep 60 ;; *) /bin/cat "{tmp_path}/answer.json" ;; esac'
    probe_that_runs(script, tmp_path)
    probe = VideoProbe(a_decoder(ffprobe=str(tmp_path / "ffprobe")), timeout_seconds=20, max_scan_seconds=0.3)
    began = time.monotonic()

    with pytest.raises(ProcessingError, match="took too long"):
        probe.read(video, Event())
    assert time.monotonic() - began < 3


def test_a_program_that_was_killed_or_cannot_start_is_a_temporary_problem(video: Path, tmp_path: Path) -> None:
    with pytest.raises(TemporaryProcessingError):
        probe_that_runs("kill -9 $$", tmp_path).read(video, Event())
    with pytest.raises(TemporaryProcessingError):
        VideoProbe(a_decoder(ffprobe=str(tmp_path / "gone")), 20, 300).read(video, Event())


def test_a_timeout_fails_for_good(video: Path, tmp_path: Path) -> None:
    with pytest.raises(ProcessingError, match="took too long"):
        probe_that_runs("/bin/sleep 60", tmp_path, timeout_seconds=0.3).read(video, Event())


def test_a_shutdown_is_not_a_failure_of_the_video(video: Path, tmp_path: Path) -> None:
    stop_requested = Event()
    Timer(0.2, stop_requested.set).start()
    began = time.monotonic()

    with pytest.raises(ProcessingStoppedError):
        probe_that_runs("/bin/sleep 60", tmp_path).read(video, stop_requested)
    assert time.monotonic() - began < 3


@pytest.mark.parametrize(
    ("size_bytes", "seconds"),
    [(0, 30), (10_000_000, 31), (1_000_000_000, 130), (2_700_000_000, 300), (10_000_000_000, 300)],
)
def test_the_time_for_a_scan_grows_with_the_file_up_to_the_limit(size_bytes: int, seconds: float) -> None:
    assert scan_timeout_seconds(size_bytes, max_seconds=300) == seconds
