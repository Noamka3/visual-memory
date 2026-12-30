"""Finds out from ffprobe's error texts whether it refused a file because of our restrictions.

Its exit code and its answer do not tell: a decoder that it may not use looks like a program that did not
run properly, a picture that is too large looks like that or like damage, and too many streams look like
too little memory.
"""

import re

from app.indexing.media_commands import FFPROBE_DECODERS, MAX_DECODED_PIXELS, MAX_LISTED_STREAMS

# The whole line has to match, with our own list or limit in it. So words from the video do not count.
_WRITTEN_BY = rb"\[[\w,.-]+ @ 0x[0-9a-f]+\] "
_REFUSED_DECODER = re.compile(
    _WRITTEN_BY + rb"Codec \([\w-]+\) not on whitelist '" + ",".join(FFPROBE_DECODERS).encode() + rb"'"
)
_TOO_LARGE_PICTURE = re.compile(
    _WRITTEN_BY
    + _WRITTEN_BY
    + rb"Picture size \d+x\d+ exceeds specified max pixel count %d, " % MAX_DECODED_PIXELS
    + rb"see the documentation if you wish to increase it"
)
_TOO_MANY_STREAMS = re.compile(
    _WRITTEN_BY
    + rb"Number of streams exceeds max_streams parameter \(%d\), " % MAX_LISTED_STREAMS
    + rb"see the documentation if you wish to increase it"
)
# Longer than each of these lines. What is longer is skipped to its end.
MAX_LINE_BYTES = 1000


class FfprobeRefusals:
    """Takes the error texts piece by piece, and keeps only the answers and the line it is in."""

    def __init__(self) -> None:
        self.decoder_was_refused = False
        self.picture_is_too_large = False
        self.has_too_many_streams = False
        self._line = b""
        self._line_is_too_long = False

    def add(self, piece: bytes) -> None:
        *ends_of_lines, begun_line = piece.split(b"\n")
        for end_of_line in ends_of_lines:
            self._add_to_line(end_of_line)
            self._judge_line()
        self._add_to_line(begun_line)

    def _add_to_line(self, text: bytes) -> None:
        if len(self._line) + len(text) > MAX_LINE_BYTES:
            self._line_is_too_long = True
            self._line = b""
        if not self._line_is_too_long:
            self._line += text

    def _judge_line(self) -> None:
        if _REFUSED_DECODER.fullmatch(self._line):
            self.decoder_was_refused = True
        if _TOO_LARGE_PICTURE.fullmatch(self._line):
            self.picture_is_too_large = True
        if _TOO_MANY_STREAMS.fullmatch(self._line):
            self.has_too_many_streams = True
        self._line = b""
        self._line_is_too_long = False
