"""Finds the duration of a video that does not state it, from the times of its packets.

A packet is a small piece of picture or sound with a start time and, usually, a length. ffprobe
prints one line for each: stream index, start, length. A long video has millions of them, so only the
earliest start and the latest end are remembered.
"""

import math

from app.indexing.video_facts import checked_duration_ms
from app.jobs.errors import ProcessingError

# A real line has about 25 characters.
MAX_LINE_BYTES = 200


class PacketTimeline:
    def __init__(self, stream_indexes: set[int]) -> None:
        """Only the packets of these streams count: the picture and the sound, not subtitles or a cover."""
        self._stream_indexes = stream_indexes
        self._incomplete_line = b""
        self._earliest_start = math.inf
        self._latest_end = -math.inf

    def add_output(self, piece: bytes) -> None:
        """Takes the next piece of ffprobe's output, which can end in the middle of a line."""
        lines = (self._incomplete_line + piece).split(b"\n")
        self._incomplete_line = lines.pop()
        for line in lines:
            self._add_line(line)
        _check_length(self._incomplete_line)

    def duration_ms(self) -> int:
        """Call it once, after the last piece."""
        self._add_line(self._incomplete_line)
        has_no_usable_packet = self._latest_end <= self._earliest_start
        if has_no_usable_packet:
            raise ProcessingError("The length of the video could not be found.")
        return checked_duration_ms(self._latest_end - self._earliest_start)

    def _add_line(self, line: bytes) -> None:
        _check_length(line)
        fields = line.decode("ascii", errors="replace").split(",")
        if len(fields) < 3 or not fields[0].isdecimal() or int(fields[0]) not in self._stream_indexes:
            return

        start = parse_seconds(fields[1])
        # Sound often begins with a short piece before zero, which players skip.
        if start is None or start < 0:
            return
        length = parse_seconds(fields[2])
        if length is None or length < 0:
            length = 0

        # A recording can begin at a late time, so the start matters as much as the end.
        self._earliest_start = min(self._earliest_start, start)
        self._latest_end = max(self._latest_end, start + length)
        # Ends the scan as soon as the video is known to be too long.
        checked_duration_ms(self._latest_end - self._earliest_start)


def parse_seconds(value: object) -> float | None:
    """A finite number, or None for anything else, such as a missing value, "N/A", "nan" or "inf"."""
    try:
        seconds = float(value)
    except (TypeError, ValueError):
        return None
    return seconds if math.isfinite(seconds) else None


def _check_length(line: bytes) -> None:
    if len(line) > MAX_LINE_BYTES:
        raise ProcessingError("The video file is damaged or incomplete.")
