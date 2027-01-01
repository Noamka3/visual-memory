"""What a decoder may send, and what it may not: it could be controlled by a video that somebody made for that."""

import io
import re
import tarfile
from collections.abc import Callable
from dataclasses import replace
from pathlib import Path

import pytest

from app.decoding.received_files import BLOCK, ExpectedFiles, ReceivedFiles, UnexpectedFilesError
from app.indexing.external_program import OutputTooLargeError

EXPECTED = ExpectedFiles(re.compile(r"\d{1,9}\.jpg|report\.txt"), max_count=5, max_bytes=100_000, required=frozenset())


def archive_of(*entries: tuple[str, bytes], change: Callable[[tarfile.TarInfo], None] = lambda _: None) -> bytes:
    """As the program tar writes it with --format=ustar."""
    target = io.BytesIO()
    with tarfile.open(fileobj=target, mode="w", format=tarfile.USTAR_FORMAT) as archive:
        for name, content in entries:
            entry = tarfile.TarInfo(name)
            entry.size = len(content)
            change(entry)
            archive.addfile(entry, io.BytesIO(content))
    return target.getvalue()


def receive(content: bytes, directory: Path, piece_size: int = 65_536) -> None:
    files = ReceivedFiles(directory, EXPECTED)
    try:
        for start in range(0, len(content), piece_size):
            files.add(content[start : start + piece_size])
        files.finish()
    finally:
        files.close()


@pytest.mark.parametrize("piece_size", [1, 100, 511, 512, 513, 65_536])
def test_files_of_every_size_arrive_unchanged_in_pieces_of_every_size(tmp_path: Path, piece_size: int) -> None:
    sent = {
        "0.jpg": b"",
        "1000.jpg": b"a",
        "2000.jpg": b"b" * BLOCK,
        "3000.jpg": b"c" * (3 * BLOCK + 1),
        "report.txt": b"the end\n",
    }

    receive(archive_of(*sent.items()), tmp_path, piece_size)

    assert {file.name: file.read_bytes() for file in tmp_path.iterdir()} == sent


def test_an_archive_without_files_is_complete(tmp_path: Path) -> None:
    receive(archive_of(), tmp_path)

    assert list(tmp_path.iterdir()) == []


@pytest.mark.parametrize(
    "name", ["../1.jpg", "/tmp/1.jpg", "a/1.jpg", "./1.jpg", "1.jpg/", "1.JPG", "1.jpg\n", "1.png", ".", "..", "x" * 90]
)
def test_only_expected_names_are_accepted(tmp_path: Path, name: str) -> None:
    directory = tmp_path / "incoming"
    directory.mkdir()

    with pytest.raises(UnexpectedFilesError):
        receive(archive_of((name, b"content")), directory)

    assert list(tmp_path.rglob("*")) == [directory]


@pytest.mark.parametrize(
    "kind",
    [tarfile.SYMTYPE, tarfile.LNKTYPE, tarfile.DIRTYPE, tarfile.CHRTYPE, tarfile.FIFOTYPE, b"x", b"g", b"L", b"\0"],
)
def test_only_regular_files_are_accepted(tmp_path: Path, kind: bytes) -> None:
    def change(entry: tarfile.TarInfo) -> None:
        entry.type, entry.linkname, entry.size = kind, "/etc/passwd", 0

    with pytest.raises(UnexpectedFilesError):
        receive(archive_of(("1.jpg", b""), change=change), tmp_path)

    assert list(tmp_path.iterdir()) == []


def test_a_second_file_with_the_same_name_is_refused(tmp_path: Path) -> None:
    with pytest.raises(UnexpectedFilesError):
        receive(archive_of(("1.jpg", b"first"), ("1.jpg", b"second")), tmp_path)


def test_a_file_that_is_already_there_is_never_written_to(tmp_path: Path) -> None:
    precious = tmp_path / "precious"
    precious.write_text("untouched")
    incoming = tmp_path / "incoming"
    incoming.mkdir()
    (incoming / "1.jpg").symlink_to(precious)

    with pytest.raises(UnexpectedFilesError):
        receive(archive_of(("1.jpg", b"content")), incoming)

    assert precious.read_text() == "untouched"


def test_too_many_files_are_refused(tmp_path: Path) -> None:
    with pytest.raises(OutputTooLargeError):
        receive(archive_of(*[(f"{number}.jpg", b"") for number in range(6)]), tmp_path)

    assert len(list(tmp_path.iterdir())) == EXPECTED.max_count


def test_too_large_files_are_refused_before_they_arrive(tmp_path: Path) -> None:
    archive = archive_of(("1.jpg", b"a" * 60_000), ("2.jpg", b"b" * 60_000))
    only_the_headers = archive[: 60_000 + 3 * BLOCK]

    with pytest.raises(OutputTooLargeError):
        receive(only_the_headers, tmp_path)

    assert [file.name for file in tmp_path.iterdir()] == ["1.jpg"]


@pytest.mark.parametrize(
    "size", [b"\x80" + b"\0" * 10 + b"\x01", b"-0000000010\0", b"0000000000x\0", b"\0" * 12, b"99999999999\0"]
)
def test_a_size_that_is_no_plain_number_is_refused(tmp_path: Path, size: bytes) -> None:
    archive = bytearray(archive_of(("1.jpg", b"content")))
    archive[124:136] = size

    with pytest.raises(UnexpectedFilesError):
        receive(bytes(archive), tmp_path)


@pytest.mark.parametrize("left_out", [1, BLOCK, 10 * BLOCK])
def test_an_archive_that_was_cut_off_is_refused(tmp_path: Path, left_out: int) -> None:
    whole = archive_of(("1.jpg", b"content" * 1000))
    without_padding = whole.rstrip(b"\0")

    with pytest.raises(UnexpectedFilesError):
        receive(without_padding[:-left_out], tmp_path)


def test_nothing_may_follow_after_the_end(tmp_path: Path) -> None:
    with pytest.raises(UnexpectedFilesError):
        receive(archive_of(("1.jpg", b"")) + archive_of(("2.jpg", b"")), tmp_path)


def test_rubbish_is_refused_at_once(tmp_path: Path) -> None:
    with pytest.raises(UnexpectedFilesError):
        receive(b"rubbish" * 1000, tmp_path)


def test_what_is_missing_is_noticed(tmp_path: Path) -> None:
    files = ReceivedFiles(tmp_path, replace(EXPECTED, required=frozenset({"report.txt"})))
    files.add(archive_of(("1.jpg", b"content")))

    with pytest.raises(UnexpectedFilesError):
        files.finish()


def test_a_long_name_in_two_parts_is_refused(tmp_path: Path) -> None:
    archive = bytearray(archive_of(("1.jpg", b"")))
    archive[345:350] = b"/etc/"

    with pytest.raises(UnexpectedFilesError):
        receive(bytes(archive), tmp_path)


def test_a_disk_that_cannot_take_a_file_is_named_as_the_reason(tmp_path: Path) -> None:
    files = ReceivedFiles(tmp_path / "gone", EXPECTED)

    with pytest.raises(FileNotFoundError):
        files.add(archive_of(("1.jpg", b"content")))
    files.close()
