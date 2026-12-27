from pathlib import Path

import pytest

from app.indexing.jpeg import read_jpeg_size
from tests.indexing.media import ffmpeg


@pytest.mark.parametrize("size", [(64, 48), (1280, 720), (34, 1110)])
def test_the_size_is_read(tmp_path: Path, size: tuple[int, int]) -> None:
    picture = f"color=red:size={size[0]}x{size[1]}"
    ffmpeg("-f", "lavfi", "-i", picture, "-frames:v", "1", tmp_path / "picture.jpg")

    assert read_jpeg_size(tmp_path / "picture.jpg") == size


def test_an_incomplete_or_different_file_has_no_size(tmp_path: Path) -> None:
    ffmpeg("-f", "lavfi", "-i", "testsrc=size=64x48", "-frames:v", "1", tmp_path / "picture.jpg")
    complete = (tmp_path / "picture.jpg").read_bytes()
    half = complete[: len(complete) // 2]
    broken_contents = [b"", b"text", half, complete[:-1], b"\xff\xd8\xff\xd9"]
    for number, content in enumerate(broken_contents):
        broken = tmp_path / f"{number}.jpg"
        broken.write_bytes(content)

        assert read_jpeg_size(broken) is None
