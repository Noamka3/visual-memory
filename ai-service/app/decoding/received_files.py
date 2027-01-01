"""Takes over the files that a decoder has made, without trusting any of it (docs/ARCHITECTURE.md, Section 6.7).

They arrive as a tar archive. Whoever controls the decoder also controls the archive: it could name a file
outside of the directory, or contain a link, a device or far too much. So only the simplest kind of entry
is understood, a regular file with an expected name, and everything else is refused. Python's tarfile would
understand all of it, and hold headers of any size in memory.
"""

import contextlib
import re
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO

from app.indexing.external_program import OutputTooLargeError

BLOCK = 512
REGULAR_FILE = b"0"
OCTAL_NUMBER = re.compile(rb"[0-7]{1,11}")


class UnexpectedFilesError(Exception):
    """The decoder sent something that no healthy decoder sends."""


@dataclass(frozen=True)
class ExpectedFiles:
    names: re.Pattern[str]
    max_count: int
    max_bytes: int
    # They have to be there if the decoder says that it has succeeded.
    required: frozenset[str] = frozenset({"report.txt"})


class ReceivedFiles:
    """Give it the archive piece by piece. Every file is new, and made by this service itself.

    Raises OutputTooLargeError for too many or too large files, which a healthy decoder can make too.
    """

    def __init__(self, directory: Path, expected: ExpectedFiles) -> None:
        self._directory = directory
        self._expected = expected
        self._names: set[str] = set()
        self._count = 0
        self._bytes = 0
        self._block = bytearray()
        self._read_block: Callable[[bytes], None] = self._read_header
        self._file: BinaryIO | None = None
        self._left_of_file = 0
        self._is_complete = False

    def add(self, piece: bytes) -> None:
        self._block.extend(piece)
        whole_blocks = len(self._block) - len(self._block) % BLOCK
        content = bytes(self._block[:whole_blocks])
        del self._block[:whole_blocks]
        for start in range(0, whole_blocks, BLOCK):
            self._read_block(content[start : start + BLOCK])

    def finish(self) -> None:
        """Raises if the archive ended too early, or if something is missing."""
        if not self._is_complete or self._block or not self._expected.required <= self._names:
            raise UnexpectedFilesError

    def close(self) -> None:
        """Also after an error, whose reason it must not hide."""
        if self._file is not None:
            with contextlib.suppress(OSError):
                self._file.close()

    def _read_header(self, header: bytes) -> None:
        is_end_of_archive = not any(header)
        if is_end_of_archive:
            self._is_complete = True
            self._read_block = self._ignore_padding
            return

        name = self._checked_name(header)
        size = _checked_size(header)
        self._names.add(name)
        self._count += 1
        self._bytes += size
        if self._count > self._expected.max_count or self._bytes > self._expected.max_bytes:
            raise OutputTooLargeError
        try:
            # "x" fails if there is anything under this name already, also a link.
            self._file = (self._directory / name).open("xb")
        except FileExistsError:
            raise UnexpectedFilesError from None
        self._left_of_file = size
        self._read_block = self._read_content
        self._close_a_finished_file()

    def _checked_name(self, header: bytes) -> str:
        name = header[:100].rstrip(b"\0").decode("ascii", errors="replace")
        # A second part of a long name. Our names are short.
        prefix = header[345:500].rstrip(b"\0")
        is_plain_file = header[156:157] == REGULAR_FILE and header[257:262] == b"ustar" and not prefix
        if not is_plain_file or not self._expected.names.fullmatch(name):
            raise UnexpectedFilesError
        return name

    def _read_content(self, block: bytes) -> None:
        content = block[: self._left_of_file]
        self._file.write(content)
        self._left_of_file -= len(content)
        self._close_a_finished_file()

    def _close_a_finished_file(self) -> None:
        if self._left_of_file == 0:
            self._file.close()
            self._file = None
            self._read_block = self._read_header

    def _ignore_padding(self, block: bytes) -> None:
        if any(block):
            raise UnexpectedFilesError


def _checked_size(header: bytes) -> int:
    """Written as octal digits. The archive has a second form for huge files, which is not understood here."""
    digits = header[124:136].rstrip(b"\0 ")
    if not OCTAL_NUMBER.fullmatch(digits):
        raise UnexpectedFilesError
    return int(digits, 8)
