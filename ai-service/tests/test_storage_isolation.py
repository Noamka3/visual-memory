"""The guard that keeps the tests away from the developer's own data (tests/conftest.py)."""

from pathlib import Path

import pytest

from app.core.config import Settings
from app.indexing.evidence_files import EvidenceFiles
from tests.conftest import REPOSITORY_DATA_DIR, content_of


@pytest.mark.parametrize(
    "directory", [REPOSITORY_DATA_DIR / "evidence", REPOSITORY_DATA_DIR, REPOSITORY_DATA_DIR / "x" / ".." / "evidence"]
)
def test_the_development_data_directory_is_refused(directory: Path) -> None:
    with pytest.raises(pytest.fail.Exception, match="development data directory"):
        EvidenceFiles(directory)


def test_the_default_setting_is_refused_too(monkeypatch: pytest.MonkeyPatch) -> None:
    """The mistake that happened once: a service in a test without a directory of its own."""
    monkeypatch.chdir(REPOSITORY_DATA_DIR.parent / "ai-service")

    with pytest.raises(pytest.fail.Exception):
        EvidenceFiles(Settings(ai_db_password="unit-test-placeholder").evidence_dir)


def test_a_temporary_directory_is_accepted(tmp_path: Path) -> None:
    EvidenceFiles(tmp_path)


def test_every_kind_of_change_is_noticed(tmp_path: Path) -> None:
    (tmp_path / "file").write_text("a")
    before = content_of(tmp_path)
    assert content_of(tmp_path) == before

    (tmp_path / "file").write_text("bb")
    assert content_of(tmp_path) != before
    (tmp_path / "file").unlink()
    assert content_of(tmp_path) != before
