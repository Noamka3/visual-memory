"""End-to-end: uploads cannot block the packaged backend, with the limits it has by default.

The details are in the backend's UploadProtectionHttpTest, with limits that make short tests possible.

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import socket
import time
from collections.abc import Iterator
from pathlib import Path
from urllib.parse import urlsplit

import pytest

from tests.conftest import unused_local_port
from tests.e2e.conftest import RunningService, backend_jar, http_get
from tests.e2e.video_api import BOUNDARY, MP4_HEADER, multipart, unfinished_uploads, upload
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

UPLOAD = multipart("Lecture", "lecture.mp4", "video/mp4", MP4_HEADER + bytes(100_000))
PLACES = 4
MANY = 300
"""More than the 200 threads of the backend."""


@pytest.fixture
def many_stalled_requests(backend: RunningService) -> Iterator[None]:
    """Requests that never send their body, and connections that never even finish their headers."""
    address = urlsplit(backend.base_url)
    headers = (
        f"POST /api/v1/videos HTTP/1.1\r\nHost: {address.netloc}\r\n"
        f"Content-Type: multipart/form-data; boundary={BOUNDARY}\r\nContent-Length: 1000000\r\n"
    ).encode()
    connections = []
    small_request = headers.replace(b"/videos", b"/folders").replace(b"multipart/form-data", b"application/json")
    for beginning in (headers + b"\r\n", headers + b"\r\n--", headers, small_request + b"\r\n{"):
        for _ in range(MANY):
            connection = socket.create_connection((address.hostname, address.port), timeout=10)
            connection.sendall(beginning)
            connections.append(connection)
    yield
    for connection in connections:
        connection.close()


def test_the_rest_of_the_api_answers_beside_hundreds_of_stalled_uploads(
    backend: RunningService, many_stalled_requests: None
) -> None:
    for path in ("/api/v1/videos", "/actuator/health/liveness", "/actuator/health/readiness"):
        answer = http_get(f"{backend.base_url}{path}")
        assert answer.status == 200
        # Blocked, it would take at least the 20 seconds that a client may pause.
        assert answer.elapsed < 5


def test_uploads_are_possible_again_when_the_stalled_ones_are_gone(backend: RunningService) -> None:
    with unfinished_uploads(backend.base_url, PLACES):
        status, headers, body = upload(backend.base_url, UPLOAD)
        assert (status, body["code"], headers["Retry-After"]) == (503, "TOO_MANY_UPLOADS", "10")

    deadline = time.monotonic() + 10
    while upload(backend.base_url, UPLOAD)[0] != 201:
        assert time.monotonic() < deadline
        time.sleep(0.05)


def test_without_enough_free_disk_space_nothing_is_received(
    isolated_database: IsolatedDatabase, tmp_path: Path
) -> None:
    storage = tmp_path / "storage"
    environment = {"VIDEO_MIN_FREE_DISK_SPACE": "10TB"}
    with backend_jar(
        isolated_database, unused_local_port(), storage, tmp_path / "backend.log", environment=environment
    ) as service:
        status, _, body = upload(service.base_url, UPLOAD)

        assert (status, body["code"]) == (507, "NOT_ENOUGH_DISK_SPACE")
        assert http_get(f"{service.base_url}/api/v1/videos").status == 200
        assert [path for path in storage.rglob("*") if path.suffix in (".tmp", ".part", ".mp4")] == []
