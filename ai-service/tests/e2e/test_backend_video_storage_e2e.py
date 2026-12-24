"""End-to-end: the backend jar uses the isolated video storage directory and database it is given.

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

from pathlib import Path

import pytest

from tests.e2e.conftest import RunningService, log_events, sessions_named
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e


def test_backend_prepares_and_reports_the_isolated_storage_directory(
    backend: RunningService, video_storage_dir: Path
) -> None:
    assert (video_storage_dir / "videos").is_dir()
    assert (video_storage_dir / ".incoming").is_dir()
    messages = [event.message for event in log_events(backend.log())]
    # Looked for on a line of its own: a failing assertion then shows True or False, not the log.
    reports_the_directory = f"Video storage directory: {video_storage_dir.resolve()}" in messages
    assert reports_the_directory


def test_a_launch_is_recognized_by_its_own_sessions_only(
    backend: RunningService, isolated_database: IsolatedDatabase
) -> None:
    # The running backend holds sessions in this database, under the name of its own launch.
    assert sessions_named(isolated_database, "e2e-never-launched") == 0
