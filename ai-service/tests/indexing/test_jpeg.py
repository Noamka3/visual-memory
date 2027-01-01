from pathlib import Path

import pytest

from app.indexing.jpeg import fits_into, read_jpeg_size
from tests.indexing.media import ffmpeg


@pytest.mark.parametrize("size", [(64, 48), (1280, 720), (34, 1110)])
def test_the_size_is_read(tmp_path: Path, size: tuple[int, int]) -> None:
    picture = f"color=red:size={size[0]}x{size[1]}"
    ffmpeg("-f", "lavfi", "-i", picture, "-frames:v", "1", tmp_path / "picture.jpg")

    assert read_jpeg_size((tmp_path / "picture.jpg").read_bytes()) == size


def test_an_incomplete_or_different_file_has_no_size(tmp_path: Path) -> None:
    ffmpeg("-f", "lavfi", "-i", "testsrc=size=64x48", "-frames:v", "1", tmp_path / "picture.jpg")
    complete = (tmp_path / "picture.jpg").read_bytes()
    half = complete[: len(complete) // 2]
    broken_contents = [b"", b"text", half, complete[:-1], b"\xff\xd8\xff\xd9"]
    for number, content in enumerate(broken_contents):
        broken = tmp_path / f"{number}.jpg"
        broken.write_bytes(content)

        assert read_jpeg_size(broken.read_bytes()) is None


@pytest.mark.parametrize(
    ("width", "height", "is_accepted"),
    [
        (640, 1280, True),
        (641, 1280, False),
        (640, 1281, False),
        (0, 100, False),
        (100, 0, False),
        (65535, 65535, False),
    ],
)
def test_the_size_that_a_picture_claims_is_checked(width: int, height: int, is_accepted: bool) -> None:
    """Whoever opened it would first reserve the memory for all of it."""
    frame = b"\xff\xc0\x00\x0b\x08" + height.to_bytes(2) + width.to_bytes(2) + b"\x01\x01\x11\x00"

    assert fits_into(b"\xff\xd8" + frame + b"\xff\xd9", 640, 1280) == is_accepted
