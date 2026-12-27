from pathlib import Path

import pytest

from app.indexing.video_files import VideoFiles
from app.jobs.errors import ProcessingError, TemporaryProcessingError

KEY = "videos/6b8f3c1e-0d5a-4c1b-9a53-2f1f0f6f7a10.mp4"


@pytest.fixture
def storage(tmp_path: Path) -> Path:
    (tmp_path / "storage" / "videos").mkdir(parents=True)
    (tmp_path / "secret.mp4").write_text("outside")
    return tmp_path / "storage"


def test_a_stored_file_is_found(storage: Path) -> None:
    (storage / KEY).write_text("video")

    assert VideoFiles(storage).find(KEY).read_text() == "video"


def test_a_missing_file_fails_for_good(storage: Path) -> None:
    with pytest.raises(ProcessingError):
        VideoFiles(storage).find(KEY)


@pytest.mark.parametrize("key", ["../secret.mp4", "videos/../../secret.mp4", "videos", "{outside}"])
def test_nothing_outside_the_storage_can_be_reached(storage: Path, key: str) -> None:
    absolute = key.replace("{outside}", str(storage.parent / "secret.mp4"))

    with pytest.raises(ProcessingError):
        VideoFiles(storage).find(absolute)


def test_a_link_that_leads_out_of_the_storage_is_refused(storage: Path) -> None:
    (storage / KEY).symlink_to(storage.parent / "secret.mp4")

    with pytest.raises(ProcessingError):
        VideoFiles(storage).find(KEY)


def test_a_storage_that_is_away_is_a_temporary_problem(tmp_path: Path) -> None:
    with pytest.raises(TemporaryProcessingError):
        VideoFiles(tmp_path / "not-mounted").find(KEY)
