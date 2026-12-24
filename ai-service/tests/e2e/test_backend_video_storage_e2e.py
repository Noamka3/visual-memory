"""End-to-end: the backend jar uses the isolated video storage directory it is given.

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

from pathlib import Path

import pytest

from tests.e2e.conftest import RunningService, log_events

pytestmark = pytest.mark.e2e


def test_backend_prepares_and_reports_the_isolated_storage_directory(
    backend: RunningService, video_storage_dir: Path
) -> None:
    assert (video_storage_dir / "videos").is_dir()
    assert (video_storage_dir / ".incoming").is_dir()
    messages = [event.message for event in log_events(backend.log())]
    assert f"Video storage directory: {video_storage_dir.resolve()}" in messages
