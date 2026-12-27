import random
import time
import tracemalloc
from itertools import pairwise

import pytest

from app.indexing.segmentation import (
    MAX_LENGTH_MS,
    MIN_LENGTH_MS,
    Segment,
    split_into_segments,
)
from app.indexing.video_facts import MAX_DURATION_MS

LENGTH, OVERLAP = 10_000, 2000
ONE_HOUR = 3_600_000


def times(duration_ms: int, length_ms: int = LENGTH, overlap_ms: int = OVERLAP) -> list[tuple[int, int]]:
    return [(segment.start_ms, segment.end_ms) for segment in split_into_segments(duration_ms, length_ms, overlap_ms)]


@pytest.mark.parametrize(
    ("duration_ms", "expected"),
    [
        pytest.param(1, [(0, 1)], id="a single millisecond"),
        pytest.param(9999, [(0, 9999)], id="just shorter than a segment"),
        pytest.param(10_000, [(0, 10_000)], id="exactly one segment"),
        pytest.param(10_001, [(0, 10_000), (8000, 10_001)], id="one millisecond more"),
        pytest.param(18_000, [(0, 10_000), (8000, 18_000)], id="exactly two segments"),
        pytest.param(30_000, [(0, 10_000), (8000, 18_000), (16_000, 26_000), (24_000, 30_000)], id="a short last one"),
    ],
)
def test_the_segments_of_a_short_video(duration_ms: int, expected: list[tuple[int, int]]) -> None:
    assert times(duration_ms) == expected


def test_without_an_overlap_the_segments_only_touch() -> None:
    assert times(25_000, overlap_ms=0) == [(0, 10_000), (10_000, 20_000), (20_000, 25_000)]


@pytest.mark.parametrize(("duration_ms", "count"), [(ONE_HOUR, 450), (MAX_DURATION_MS, 5400)])
def test_the_number_of_segments_of_a_long_video(duration_ms: int, count: int) -> None:
    assert len(times(duration_ms)) == count


def assert_rules_hold(segments: list[Segment], duration_ms: int, length_ms: int, overlap_ms: int) -> None:
    assert segments[0].start_ms == 0
    assert segments[-1].end_ms == duration_ms
    for segment in segments:
        assert type(segment.start_ms) is int
        assert type(segment.end_ms) is int
        assert 0 <= segment.start_ms < segment.end_ms <= duration_ms
    for segment, following in pairwise(segments):
        assert segment.end_ms - segment.start_ms == length_ms, "only the last one may be shorter"
        assert segment.end_ms - following.start_ms == overlap_ms, "neither a gap nor another overlap"
        assert following.start_ms > segment.start_ms
    has_several = len(segments) > 1
    if has_several:
        assert segments[-1].end_ms - segments[-1].start_ms > overlap_ms, "the last one shows something new"


def test_the_rules_hold_for_many_durations_and_settings() -> None:
    chance = random.Random(1)
    for _ in range(500):
        length_ms = chance.randint(MIN_LENGTH_MS, MAX_LENGTH_MS)
        overlap_ms = chance.randint(0, length_ms // 2)
        duration_ms = chance.randint(1, 10 * length_ms)

        segments = split_into_segments(duration_ms, length_ms, overlap_ms)

        assert_rules_hold(segments, duration_ms, length_ms, overlap_ms)


@pytest.mark.parametrize("difference_ms", [-1, 0, 1])
@pytest.mark.parametrize("count", [1, 2, 3, 100])
def test_the_rules_hold_around_every_boundary(count: int, difference_ms: int) -> None:
    """Around the durations that end exactly with a segment."""
    duration_ms = LENGTH + (count - 1) * (LENGTH - OVERLAP) + difference_ms

    segments = split_into_segments(duration_ms, LENGTH, OVERLAP)

    assert_rules_hold(segments, duration_ms, LENGTH, OVERLAP)
    assert len(segments) == (count + 1 if difference_ms > 0 else count)


def test_the_longest_video_with_the_most_demanding_settings() -> None:
    """Twelve hours, the shortest segments and the largest overlap: a new segment every second."""
    overlap_ms = MIN_LENGTH_MS // 2
    tracemalloc.start()
    began = time.perf_counter()

    segments = split_into_segments(MAX_DURATION_MS, MIN_LENGTH_MS, overlap_ms)

    seconds = time.perf_counter() - began
    kept_bytes, _ = tracemalloc.get_traced_memory()
    tracemalloc.stop()
    assert len(segments) == 43_199
    assert_rules_hold(segments, MAX_DURATION_MS, MIN_LENGTH_MS, overlap_ms)
    assert seconds < 5
    assert kept_bytes < 20_000_000


def test_the_same_video_always_gets_the_same_segments() -> None:
    first = split_into_segments(734_167, LENGTH, OVERLAP)

    assert split_into_segments(734_167, LENGTH, OVERLAP) == first
    assert first == sorted(first, key=lambda segment: segment.start_ms)
    assert len(set(first)) == len(first)


@pytest.mark.parametrize("duration_ms", [0, -1, MAX_DURATION_MS + 1])
def test_an_impossible_duration_is_refused(duration_ms: int) -> None:
    with pytest.raises(ValueError, match="duration"):
        split_into_segments(duration_ms, LENGTH, OVERLAP)


@pytest.mark.parametrize(
    ("length_ms", "overlap_ms"),
    [
        pytest.param(MIN_LENGTH_MS - 1, 0, id="too short"),
        pytest.param(MAX_LENGTH_MS + 1, 0, id="too long"),
        pytest.param(10_000, -1, id="negative overlap, which would leave gaps"),
        pytest.param(10_000, 5001, id="overlap of more than half"),
        pytest.param(10_000, 10_000, id="overlap that would never move on"),
    ],
)
def test_settings_that_make_no_sense_are_refused(length_ms: int, overlap_ms: int) -> None:
    with pytest.raises(ValueError, match="segment"):
        split_into_segments(ONE_HOUR, length_ms, overlap_ms)
