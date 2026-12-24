"""Unit tests (no Docker, not marked e2e) of the checks that keep the end-to-end backend away from development data.

Each check is shown failing: a check that could only pass would prove nothing.
"""

import json
from pathlib import Path

import pytest

from tests.e2e.conftest import (
    REPOSITORY_DIR,
    reported_storage_directories,
    require_isolation,
    require_outside_the_repository,
)

OUTSIDE = REPOSITORY_DIR.parent / "not-this-repository"


def backend_log(storage_dir: Path) -> str:
    """Two lines in the form of the backend's log, the second its start-up line for this directory."""
    events = [
        {"log": {"level": "INFO"}, "message": "Starting BackendApplication"},
        {"log": {"level": "INFO"}, "message": f"Video storage directory: {storage_dir}"},
    ]
    return "\n".join(json.dumps(event) for event in events)


def test_directories_outside_the_repository_are_accepted() -> None:
    require_outside_the_repository(OUTSIDE / "storage", OUTSIDE / "logs")


@pytest.mark.parametrize("inside", [REPOSITORY_DIR / "data" / "storage", REPOSITORY_DIR / "ai-service"])
def test_a_directory_inside_the_repository_is_refused(inside: Path) -> None:
    with pytest.raises(pytest.fail.Exception, match="outside the repository"):
        require_outside_the_repository(OUTSIDE, inside)


def test_the_storage_directory_is_read_from_the_start_up_line(tmp_path: Path) -> None:
    assert reported_storage_directories(backend_log(tmp_path)) == [str(tmp_path)]


def test_a_backend_that_uses_what_it_was_given_is_accepted(tmp_path: Path) -> None:
    require_isolation(backend_log(tmp_path.resolve()), tmp_path, sessions=10)


def test_a_backend_that_reports_another_storage_directory_is_refused(tmp_path: Path) -> None:
    with pytest.raises(pytest.fail.Exception, match="storage directory"):
        require_isolation(backend_log(tmp_path.resolve() / "elsewhere"), tmp_path, sessions=10)


def test_a_backend_that_reports_no_storage_directory_is_refused(tmp_path: Path) -> None:
    with pytest.raises(pytest.fail.Exception, match="storage directory"):
        require_isolation("", tmp_path, sessions=10)


def test_a_backend_without_a_session_in_the_isolated_database_is_refused(tmp_path: Path) -> None:
    with pytest.raises(pytest.fail.Exception, match="no session in the isolated database"):
        require_isolation(backend_log(tmp_path.resolve()), tmp_path, sessions=0)
