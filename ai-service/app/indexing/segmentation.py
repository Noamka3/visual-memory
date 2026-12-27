"""Divides the time of a video into short, overlapping segments (docs/ARCHITECTURE.md, Section 6.2).

Only a list of times is made. The video file is neither read nor changed. All times are whole
milliseconds, so nothing is rounded, however long the video is.
"""

from dataclasses import dataclass

from app.indexing.video_facts import MAX_DURATION_MS

MIN_LENGTH_MS = 2000
MAX_LENGTH_MS = 60_000


@dataclass(frozen=True)
class Segment:
    """From start_ms up to, but not including, end_ms."""

    start_ms: int
    end_ms: int


def split_into_segments(duration_ms: int, length_ms: int, overlap_ms: int) -> list[Segment]:
    """Covers the whole video, from 0 to its last millisecond, in the order of time.

    Every segment has the same length, and starts overlap_ms before the end of the one before. Only
    the last one can be shorter. It is always longer than the overlap, so it always adds something.
    """
    if not 0 < duration_ms <= MAX_DURATION_MS:
        raise ValueError("the duration is outside the supported range")
    check_segment_settings(length_ms, overlap_ms)

    segments = []
    start_ms = 0
    while True:
        end_ms = min(start_ms + length_ms, duration_ms)
        segments.append(Segment(start_ms, end_ms))
        if end_ms == duration_ms:
            return segments
        start_ms = end_ms - overlap_ms


def check_segment_settings(length_ms: int, overlap_ms: int) -> None:
    if not MIN_LENGTH_MS <= length_ms <= MAX_LENGTH_MS:
        raise ValueError(f"the segment length must be from {MIN_LENGTH_MS} to {MAX_LENGTH_MS} ms")
    if not 0 <= overlap_ms <= length_ms // 2:
        raise ValueError("the segment overlap must be from 0 to half of the segment length")
