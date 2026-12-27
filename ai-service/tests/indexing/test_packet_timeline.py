import math
import tracemalloc

import pytest

from app.indexing.packet_timeline import MAX_LINE_BYTES, PacketTimeline, parse_seconds
from app.indexing.video_facts import MAX_DURATION_MS
from app.jobs.errors import ProcessingError

PICTURE, SOUND, SUBTITLES = 0, 1, 2
TWELVE_HOURS = MAX_DURATION_MS // 1000


def duration_of(output: str) -> int:
    timeline = PacketTimeline({PICTURE, SOUND})
    timeline.add_output(output.encode())
    return timeline.duration_ms()


@pytest.mark.parametrize(
    ("output", "duration_ms"),
    [
        pytest.param("0,0.0,0.04\n0,0.04,0.04\n", 80, id="the length of the last packet counts"),
        pytest.param("0,0.0,N/A\n0,2.0,N/A\n", 2000, id="packets without a length"),
        pytest.param("0,0.0,0.04\n0,2.0,-5\n", 2000, id="a negative length counts as none"),
        pytest.param("0,3600.0,0.5\n0,3601.0,0.5\n", 1500, id="a recording that starts at one hour"),
        pytest.param("0,1.0,0.1\n0,3.0,0.1\n0,2.0,0.1\n0,0.5,0.1\n", 2600, id="packets that are not in order"),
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
def test_the_duration_is_the_time_between_the_first_start_and_the_last_end(output: str, duration_ms: int) -> None:
    assert duration_of(output) == duration_ms


@pytest.mark.parametrize("output", ["", "\n", "0,N/A,N/A\n", "0,-3,1\n", "2,0,5\n", "0,1.0,0\n"])
def test_without_a_usable_time_there_is_no_duration(output: str) -> None:
    with pytest.raises(ProcessingError, match="could not be found"):
        duration_of(output)


def test_the_output_can_be_cut_at_any_place() -> None:
    output = b"0,0.0,0.5\n1,0.25,0.5\n0,12.5,0.5\n"
    for size in range(1, len(output) + 1):
        timeline = PacketTimeline({PICTURE, SOUND})
        for start in range(0, len(output), size):
            timeline.add_output(output[start : start + size])

        assert timeline.duration_ms() == 13000


def test_exactly_twelve_hours_is_accepted_and_more_ends_the_scan_at_once() -> None:
    assert duration_of(f"0,0,1\n0,{TWELVE_HOURS - 1},1\n") == MAX_DURATION_MS

    timeline = PacketTimeline({PICTURE})
    with pytest.raises(ProcessingError, match="longer than 12 hours"):
        timeline.add_output(f"0,0,1\n0,{TWELVE_HOURS - 1},1.001\n".encode())


def test_a_late_start_does_not_count_towards_the_twelve_hours() -> None:
    assert duration_of(f"0,{TWELVE_HOURS * 5},1\n") == 1000


def test_a_line_has_a_strict_size_limit() -> None:
    longest = b"0,0.0,1," + b"x" * (MAX_LINE_BYTES - 8)
    timeline = PacketTimeline({PICTURE})
    timeline.add_output(longest + b"\n" + longest)
    assert timeline.duration_ms() == 1000

    for too_long in (longest + b"x\n", longest + b"x"):
        with pytest.raises(ProcessingError, match="damaged"):
            PacketTimeline({PICTURE}).add_output(too_long)


def test_the_memory_does_not_grow_with_the_number_of_packets() -> None:
    timeline = PacketTimeline({PICTURE})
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
