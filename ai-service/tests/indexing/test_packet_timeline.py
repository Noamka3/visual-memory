import math
import tracemalloc

import pytest

from app.indexing.packet_timeline import MAX_LINE_BYTES, PacketTimeline, parse_seconds
from app.indexing.video_facts import MAX_DURATION_MS
from app.jobs.errors import ProcessingError

PICTURE, SOUND, SUBTITLES = 0, 1, 2
TWELVE_HOURS = MAX_DURATION_MS // 1000


def end_of(output: str) -> int:
    timeline = PacketTimeline({PICTURE, SOUND}, PICTURE)
    timeline.add_output(output.encode())
    timeline.finish()
    return timeline.end_ms()


@pytest.mark.parametrize(
    ("output", "duration_ms"),
    [
        pytest.param("0,0.0,0.04\n0,0.04,0.04\n", 80, id="the length of the last packet counts"),
        pytest.param("0,0.0,N/A\n0,2.0,N/A\n", 2000, id="packets without a length"),
        pytest.param("0,0.0,0.04\n0,2.0,-5\n", 2000, id="a negative length counts as none"),
        pytest.param("0,3600.0,0.5\n0,3601.0,0.5\n", 3_601_500, id="a recording that starts at one hour"),
        pytest.param("0,1.0,0.1\n0,3.0,0.1\n0,2.0,0.1\n0,0.5,0.1\n", 3100, id="packets that are not in order"),
        pytest.param("0,0.0,1\n1,0.0,3\n", 3000, id="sound that is longer than the picture"),
        pytest.param("0,0.0,1\n2,0.0,99\n7,0.0,99\n", 1000, id="other streams do not count"),
        pytest.param("1,-0.02,0.02\n0,0.0,1\n", 1000, id="sound before zero"),
        pytest.param("0,0.0,1,\n0,1.0,1,side data\n", 2000, id="extra fields"),
        pytest.param("0,0.0,1\n0,1.0,1", 2000, id="no line break at the end"),
        pytest.param(
            "0,0.0,1\nrubbish\n\n0\n0,abc,1\n0,nan,1\n0,inf,1\n0,N/A,1\n\xff,0,9\n", 1000, id="unusable lines"
        ),
        pytest.param("0,0.0,inf\n0,1.0,nan\n", 1000, id="lengths that are not finite"),
    ],
)
def test_the_end_is_that_of_the_last_packet_on_the_clock_of_the_file(output: str, duration_ms: int) -> None:
    assert end_of(output) == duration_ms


@pytest.mark.parametrize("output", ["", "\n", "0,N/A,N/A\n", "0,-3,1\n", "2,0,5\n", "0,0.0,0\n"])
def test_without_a_usable_time_there_is_no_duration(output: str) -> None:
    with pytest.raises(ProcessingError, match="could not be found"):
        end_of(output)


def test_the_output_can_be_cut_at_any_place() -> None:
    output = b"0,0.0,0.5\n1,0.25,0.5\n0,12.5,0.5\n"
    for size in range(1, len(output) + 1):
        timeline = PacketTimeline({PICTURE, SOUND}, PICTURE)
        for start in range(0, len(output), size):
            timeline.add_output(output[start : start + size])

        timeline.finish()
        assert timeline.end_ms() == 13000


def test_exactly_twelve_hours_is_accepted_and_more_ends_the_scan_at_once() -> None:
    assert end_of(f"0,0,1\n0,{TWELVE_HOURS - 1},1\n") == MAX_DURATION_MS

    timeline = PacketTimeline({PICTURE}, PICTURE)
    with pytest.raises(ProcessingError, match="longer than 12 hours"):
        timeline.add_output(f"0,0,1\n0,{TWELVE_HOURS - 1},1.001\n".encode())


def test_the_twelve_hours_are_those_of_the_players_timeline() -> None:
    """Until step 2.10 only the time from start to end counted. The player's timeline begins at 0."""
    with pytest.raises(ProcessingError, match="longer than 12 hours"):
        end_of(f"0,{TWELVE_HOURS * 5},1\n")


def test_a_line_has_a_strict_size_limit() -> None:
    longest = b"0,0.0,1," + b"x" * (MAX_LINE_BYTES - 8)
    timeline = PacketTimeline({PICTURE}, PICTURE)
    timeline.add_output(longest + b"\n" + longest)
    timeline.finish()
    assert timeline.end_ms() == 1000

    for too_long in (longest + b"x\n", longest + b"x"):
        with pytest.raises(ProcessingError, match="damaged"):
            PacketTimeline({PICTURE}, PICTURE).add_output(too_long)


def test_the_memory_does_not_grow_with_the_number_of_packets() -> None:
    timeline = PacketTimeline({PICTURE}, PICTURE)
    piece = b"0,1.000000,0.040000\n" * 3000
    timeline.add_output(piece)

    tracemalloc.start()
    for _ in range(100):
        timeline.add_output(piece)
    kept, _ = tracemalloc.get_traced_memory()
    tracemalloc.stop()

    assert kept < 10_000


@pytest.mark.parametrize("value", [None, "", "N/A", "nan", "inf", "-inf", "1e999", "abc", {}])
def test_what_is_not_a_finite_number_is_no_time(value: object) -> None:
    assert parse_seconds(value) is None


def test_a_finite_number_is_a_time() -> None:
    assert parse_seconds("1.5") == 1.5
    assert math.isfinite(parse_seconds("-3"))


def test_the_seconds_with_pictures_are_remembered() -> None:
    timeline = PacketTimeline({PICTURE, SOUND}, PICTURE)
    timeline.add_output(b"0,0.0,0.5\n0,0.5,0.5\n1,1.0,1.0\n0,2.9,0.1\n0,7.0,0.1")
    timeline.finish()

    assert timeline.seconds_with_pictures == {0, 2, 7}


@pytest.mark.parametrize(
    ("printed", "time_ms"), [("9.0045", 9005), ("1024.9995", 1_025_000), ("1024.999499", 1_024_999), ("7.0", 7000)]
)
def test_half_a_millisecond_is_rounded_up_like_ffmpeg_does(printed: str, time_ms: int) -> None:
    """Python rounds a half to the even number, and 1024.9995 * 1000 is slightly less than it should be."""
    timeline = PacketTimeline({PICTURE}, PICTURE)
    timeline.add_output(f"0,{printed},1.0,K__\n".encode())
    timeline.finish()

    assert (timeline.last_picture_ms, timeline.seconds_with_pictures) == (time_ms, {time_ms // 1000})


def test_what_was_trimmed_off_does_not_belong_to_the_video() -> None:
    """An MP4 can still contain it. ffprobe marks these packets with D, for "discard"."""
    timeline = PacketTimeline({PICTURE}, PICTURE)
    timeline.add_output(b"0,0.0,1.0,K__\n0,1.0,1.0,___\n0,2.0,1.0,_D_\n0,9.0,1.0,KD_\n")
    timeline.finish()

    assert (timeline.end_ms(), timeline.last_picture_ms, timeline.seconds_with_pictures) == (2000, 1000, {0, 1})


def test_a_picture_belongs_to_the_second_of_its_time_in_whole_milliseconds() -> None:
    """ffmpeg reports the picture at 1.9996 s with the time 2000, so nothing is expected in second 1."""
    timeline = PacketTimeline({PICTURE}, PICTURE)
    timeline.add_output(b"0,1.9996,0.1\n0,3.9994,0.1\n")
    timeline.finish()

    assert timeline.seconds_with_pictures == {2, 3}
    assert timeline.last_picture_ms == 3999
