"""End-to-end: what the packaged backend leaves behind when it is killed is gone after the next start.

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import http.client
import os
import threading
import time
from collections.abc import Callable
from contextlib import AbstractContextManager
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import pytest

from tests.conftest import unused_local_port
from tests.e2e.conftest import STOP_SECONDS, RunningService, backend_jar, log_events
from tests.e2e.video_api import BOUNDARY, MP4_HEADER, fetch, multipart, upload
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

WAIT_SECONDS = 60
CONTENT = MP4_HEADER + bytes(300_000)
# Large enough that the backend is still copying it when the test has seen the first part.
LARGE_CONTENT_BYTES = 400_000_000

StartBackend = Callable[[], AbstractContextManager[RunningService]]


@pytest.fixture
def storage(tmp_path: Path) -> Path:
    return tmp_path / "storage"


@pytest.fixture
def start_backend(isolated_database: IsolatedDatabase, storage: Path, tmp_path: Path) -> StartBackend:
    """Starts the backend again and again, always with the same storage directory."""

    def start() -> AbstractContextManager[RunningService]:
        log_directory = tmp_path / f"run-{uuid4().hex}"
        log_directory.mkdir()
        return backend_jar(isolated_database, unused_local_port(), storage, log_directory / "backend.log")

    return start


def names_in(directory: Path) -> list[str]:
    return sorted(entry.name for entry in directory.iterdir())


def wait_for_content_in(directory: Path) -> None:
    deadline = time.monotonic() + WAIT_SECONDS
    while time.monotonic() < deadline:
        if any(entry.stat().st_size > 0 for entry in directory.iterdir()):
            return
        time.sleep(0.001)
    pytest.fail(f"nothing arrived in {directory.name}")


def kill(service: RunningService) -> None:
    service.process.kill()
    service.process.wait(STOP_SECONDS)


def messages_of(service: RunningService) -> list[str]:
    return [event.message for event in log_events(service.log())]


def assert_cleaned_before_the_first_request(service: RunningService, directories: set[str]) -> None:
    """Later, a temporary file could belong to an upload that is running."""
    messages = messages_of(service)
    started = next(i for i, message in enumerate(messages) if message.startswith("Tomcat started on port"))
    cleaned = {message.rsplit(" ", 1)[1]: i for i, message in enumerate(messages) if message.startswith("Removed ")}
    assert set(cleaned) == directories
    assert all(position < started for position in cleaned.values()), (cleaned, started)


def store_video(service: RunningService) -> str:
    status, _, body = upload(service.base_url, multipart("Lecture", "lecture.mp4", "video/mp4", CONTENT))
    assert status == 201
    return str(body["videoId"])


def assert_plays(service: RunningService, video_id: str) -> None:
    status, _, content = fetch(service.base_url, f"/api/v1/videos/{video_id}/content")
    assert (status, content == CONTENT) == (200, True)


def test_a_request_that_was_cut_off_by_a_crash_leaves_nothing(start_backend: StartBackend, storage: Path) -> None:
    with start_backend() as backend:
        video_id = store_video(backend)
        connection = http.client.HTTPConnection(urlsplit(backend.base_url).netloc, timeout=WAIT_SECONDS)
        connection.putrequest("POST", "/api/v1/videos")
        connection.putheader("Content-Type", f"multipart/form-data; boundary={BOUNDARY}")
        connection.putheader("Content-Length", "50000000")
        connection.endheaders()
        connection.send(multipart("Lecture", "lecture.mp4", "video/mp4", CONTENT)[:200_000])
        wait_for_content_in(storage / ".requests")
        kill(backend)
        connection.close()
    assert names_in(storage / ".requests") != []

    with start_backend() as backend:
        assert names_in(storage / ".requests") == []
        assert names_in(storage / "videos") == [f"{video_id}.mp4"]
        assert_plays(backend, video_id)
        assert_cleaned_before_the_first_request(backend, {".requests"})


def test_a_file_that_was_being_copied_during_a_crash_is_removed(start_backend: StartBackend, storage: Path) -> None:
    body = multipart("Lecture", "lecture.mp4", "video/mp4", MP4_HEADER + bytes(LARGE_CONTENT_BYTES))

    def upload_until_the_crash(base_url: str) -> None:
        with pytest.raises(OSError):
            upload(base_url, body)

    with start_backend() as backend:
        client = threading.Thread(target=upload_until_the_crash, args=(backend.base_url,))
        client.start()
        wait_for_content_in(storage / ".incoming")
        kill(backend)
        client.join(WAIT_SECONDS)
    assert len(names_in(storage / ".incoming")) == 1
    assert names_in(storage / ".requests") != []
    assert names_in(storage / "videos") == []

    with start_backend() as backend:
        assert names_in(storage / ".incoming") == []
        assert names_in(storage / ".requests") == []
        assert_cleaned_before_the_first_request(backend, {".incoming", ".requests"})


def test_a_second_name_that_came_back_does_not_keep_a_deleted_video(start_backend: StartBackend, storage: Path) -> None:
    """After a power cut, the temporary name of a stored video can be there again (ARCHITECTURE §10.5)."""
    with start_backend() as backend:
        video_id = store_video(backend)
        stored_file = storage / "videos" / f"{video_id}.mp4"
        os.link(stored_file, storage / ".incoming" / f"{uuid4()}.part")
        kill(backend)

    with start_backend() as backend:
        assert stored_file.stat().st_nlink == 1
        assert_plays(backend, video_id)


def test_a_second_backend_is_refused_on_another_port_and_disturbs_nothing(
    start_backend: StartBackend, storage: Path
) -> None:
    with start_backend() as first:
        video_id = store_video(first)
        # Used after storing, playing and deleting a video: none of them may lose the lock.
        assert_plays(first, video_id)
        assert fetch(first.base_url, f"/api/v1/videos/{store_video(first)}", "DELETE")[0] == 204
        file_of_an_active_upload = storage / ".incoming" / f"{uuid4()}.part"
        file_of_an_active_upload.write_bytes(b"still being written")

        second = start_backend()
        with pytest.raises(RuntimeError, match="process exited with code 1"), second:
            pass

        assert file_of_an_active_upload.read_bytes() == b"still being written"
        assert_plays(first, video_id)
        kill(first)

    # The system has released the lock of the killed backend.
    with start_backend() as backend:
        assert not file_of_an_active_upload.exists()
        assert_plays(backend, video_id)


def test_the_refused_backend_says_why(start_backend: StartBackend, tmp_path: Path) -> None:
    with start_backend():
        before = set(tmp_path.glob("run-*"))
        with pytest.raises(RuntimeError), start_backend():
            pass
        (refused,) = set(tmp_path.glob("run-*")) - before
        reason = "VIDEO_STORAGE_DIR (app.video-storage.dir) is already used by another running backend."
        is_named = reason in (refused / "backend.log").read_text(encoding="utf-8")
        assert is_named
