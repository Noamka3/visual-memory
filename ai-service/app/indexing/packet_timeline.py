"""Finds the end of a video from the times of its packets, when the file does not state it reliably.

A packet is a small piece of picture or sound with a start time and, usually, a length. ffprobe
prints one line for each: stream index, start, length, flags. A long video has millions of them, so only the
latest end is remembered, and in which seconds there are pictures.
"""

import math

from app.indexing.video_facts import checked_duration_ms
from app.jobs.errors import ProcessingError

# A real line has about 25 characters.
MAX_LINE_BYTES = 200


class PacketTimeline:
    def __init__(self, stream_indexes: set[int], picture_index: int) -> None:
        """Only the packets of these streams count: the picture and the sound, not subtitles or a cover."""
        self._stream_indexes = stream_indexes
        self._picture_index = picture_index
        # The whole seconds in which the file has pictures: at most 43,200, for twelve hours.
        self.seconds_with_pictures: set[int] = set()
        self.last_picture_ms = 0
        self._incomplete_line = b""
        self._latest_end = 0.0

    def add_output(self, piece: bytes) -> None:
        """Takes the next piece of ffprobe's output, which can end in the middle of a line."""
        lines = (self._incomplete_line + piece).split(b"\n")
        self._incomplete_line = lines.pop()
        for line in lines:
            self._add_line(line)
        _check_length(self._incomplete_line)

    def finish(self) -> None:
        """Call it after the last piece, which may have no line break at its end."""
        self._add_line(self._incomplete_line)
        self._incomplete_line = b""

    def end_ms(self) -> int:
        """The end on the file's own clock."""
        has_no_usable_packet = self._latest_end == 0
        if has_no_usable_packet:
            raise ProcessingError("The length of the video could not be found.")
        return checked_duration_ms(self._latest_end)

    def _add_line(self, line: bytes) -> None:
        _check_length(line)
        fields = line.decode("ascii", errors="replace").split(",")
        if len(fields) < 3 or not fields[0].isdecimal() or int(fields[0]) not in self._stream_indexes:
            return
        # Trimmed off, but still in the file. ffmpeg gives out no picture for it, and Chrome does not show it.
        is_discarded = len(fields) > 3 and "D" in fields[3]
        if is_discarded:
            return

        start = parse_seconds(fields[1])
        # Sound often begins with a short piece before zero, which players skip.
        if start is None or start < 0:
            return
        length = parse_seconds(fields[2])
        if length is None or length < 0:
            length = 0

        self._latest_end = max(self._latest_end, start + length)
        if int(fields[0]) == self._picture_index:
            # In whole milliseconds, like the times of the pictures that ffmpeg decodes. It rounds a half up.
            # The tiny addition is for halves that a float cannot hold exactly. ffprobe prints microseconds.
            time_ms = int(start * 1000 + 0.5 + 1e-6)
            self.seconds_with_pictures.add(time_ms // 1000)
            self.last_picture_ms = max(self.last_picture_ms, time_ms)
        # Ends the scan as soon as the video is known to be too long.
        checked_duration_ms(self._latest_end)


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
