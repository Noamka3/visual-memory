"""End-to-end: a video uploaded to the packaged backend jar is played back byte for byte.

Real HTTP to the jar, the isolated video storage directory and the throwaway database (see
conftest.py). Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import hashlib
import http.client
import json
import os
from collections.abc import Iterator
from pathlib import Path
from urllib.parse import urlsplit

import pytest

from tests.e2e.conftest import RunningService, backend_jar, digest
from tests.e2e.test_backend_video_catalog_e2e import get
from tests.e2e.test_backend_video_upload_e2e import BOUNDARY, MP4_HEADER, multipart, upload
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

CHUNK = 1024 * 1024
# The JVM's whole heap is a quarter of the video, so neither the upload nor the playback can hold it.
SMALL_HEAP = ("-Xmx96m",)
LARGE_VIDEO_BYTES = 384 * CHUNK


def fetch(
    base_url: str, path: str, method: str = "GET", headers: dict[str, str] | None = None
) -> tuple[int, dict[str, str], bytes]:
    address = urlsplit(base_url)
    connection = http.client.HTTPConnection(address.hostname or "", address.port, timeout=60)
    try:
        connection.request(method, path, headers=headers or {})
        response = connection.getresponse()
        return response.status, {name.lower(): value for name, value in response.getheaders()}, response.read()
    finally:
        connection.close()


def playback_url_of_new_video(base_url: str, content: bytes) -> str:
    status, headers, _ = upload(base_url, multipart("playback", "clip.mp4", "video/mp4", content))
    assert status == 201
    _, _, details = get(base_url, headers["Location"])
    return str(details["playbackUrl"])


def test_the_playback_url_returns_the_uploaded_bytes_whole_and_in_ranges(backend: RunningService) -> None:
    content = MP4_HEADER + os.urandom(3 * CHUNK + 4321)
    size = len(content)
    playback_url = playback_url_of_new_video(backend.base_url, content)

    status, headers, body = fetch(backend.base_url, playback_url)

    assert status == 200
    assert headers["content-type"] == "video/mp4"
    assert headers["content-length"] == str(size)
    assert headers["accept-ranges"] == "bytes"
    assert headers["x-content-type-options"] == "nosniff"
    assert "content-range" not in headers
    assert hashlib.sha256(body).digest() == hashlib.sha256(content).digest()

    status, headers, body = fetch(backend.base_url, playback_url, method="HEAD", headers={"Range": "bytes=0-9"})

    assert status == 200
    assert headers["content-length"] == str(size)
    assert "content-range" not in headers
    assert body == b""

    assembled = hashlib.sha256()
    assembled_bytes = 0
    for start in range(0, size, CHUNK):
        end = min(start + CHUNK, size) - 1
        status, headers, body = fetch(backend.base_url, playback_url, headers={"Range": f"bytes={start}-{end}"})
        assert status == 206
        assert headers["content-range"] == f"bytes {start}-{end}/{size}"
        assert headers["content-length"] == str(end - start + 1)
        assembled.update(body)
        assembled_bytes += len(body)
    assert (assembled_bytes, assembled.hexdigest()) == digest(content)

    status, headers, body = fetch(backend.base_url, playback_url, headers={"Range": "bytes=-1000"})

    assert status == 206
    assert headers["content-range"] == f"bytes {size - 1000}-{size - 1}/{size}"
    assert body == content[-1000:]


def test_ranges_that_cannot_be_served_are_small_problems_or_the_whole_file(backend: RunningService) -> None:
    content = MP4_HEADER + os.urandom(5000)
    size = len(content)
    playback_url = playback_url_of_new_video(backend.base_url, content)

    status, headers, body = fetch(backend.base_url, playback_url, headers={"Range": f"bytes={size}-"})

    assert status == 416
    assert headers["content-range"] == f"bytes */{size}"
    assert headers["content-type"] == "application/problem+json"
    assert "accept-ranges" not in headers
    assert json.loads(body)["code"] == "RANGE_NOT_SATISFIABLE"

    status, headers, body = fetch(backend.base_url, playback_url, headers={"Range": "bytes=10-5"})

    assert status == 400
    assert headers["content-type"] == "application/problem+json"
    assert json.loads(body)["code"] == "INVALID_RANGE"

    for ignored in ({"Range": "bytes=0-9,20-29"}, {"Range": "items=0-9"}, {"Range": "bytes=0-9", "If-Range": '"x"'}):
        status, headers, body = fetch(backend.base_url, playback_url, headers=ignored)

        assert status == 200, ignored
        assert "content-range" not in headers
        assert digest(body) == digest(content), ignored


@pytest.fixture(scope="module")
def small_heap_backend(
    isolated_database: IsolatedDatabase,
    ai_service_port: int,
    tmp_path_factory: pytest.TempPathFactory,
) -> Iterator[RunningService]:
    log_path = tmp_path_factory.mktemp("e2e-small-heap") / "backend.log"
    storage_dir = tmp_path_factory.mktemp("video-storage-small-heap")
    with backend_jar(isolated_database, ai_service_port, storage_dir, log_path, jvm_options=SMALL_HEAP) as service:
        yield service


def large_video_parts() -> Iterator[bytes]:
    """A multipart upload whose file is produced piece by piece; each megabyte differs from the others."""
    yield (
        f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="title"\r\n\r\nlarge\r\n'
        f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="file"; filename="large.mp4"\r\n'
        "Content-Type: video/mp4\r\n\r\n"
    ).encode()
    yield from large_video_content()
    yield f"\r\n--{BOUNDARY}--\r\n".encode()


def large_video_content() -> Iterator[bytes]:
    yield MP4_HEADER + bytes(CHUNK - len(MP4_HEADER))
    for index in range(1, LARGE_VIDEO_BYTES // CHUNK):
        yield index.to_bytes(8, "big") * (CHUNK // 8)


def test_a_video_four_times_the_heap_is_uploaded_and_played_back(small_heap_backend: RunningService) -> None:
    expected = hashlib.sha256()
    for piece in large_video_content():
        expected.update(piece)
    body_length = sum(len(part) for part in large_video_parts())
    address = urlsplit(small_heap_backend.base_url)

    connection = http.client.HTTPConnection(address.hostname or "", address.port, timeout=300)
    try:
        connection.request(
            "POST",
            "/api/v1/videos",
            body=large_video_parts(),
            headers={
                "Content-Type": f"multipart/form-data; boundary={BOUNDARY}",
                "Content-Length": str(body_length),
            },
        )
        response = connection.getresponse()
        created = json.loads(response.read())
        assert response.status == 201, created
        location = response.getheader("Location")
    finally:
        connection.close()

    received = hashlib.sha256()
    received_bytes = 0
    connection = http.client.HTTPConnection(address.hostname or "", address.port, timeout=300)
    try:
        connection.request("GET", f"{location}/content")
        response = connection.getresponse()
        assert response.status == 200
        assert response.getheader("Content-Length") == str(LARGE_VIDEO_BYTES)
        while piece := response.read(CHUNK):
            received.update(piece)
            received_bytes += len(piece)
    finally:
        connection.close()

    assert received_bytes == LARGE_VIDEO_BYTES
    assert received.digest() == expected.digest()

    last = LARGE_VIDEO_BYTES - 1
    status, headers, body = fetch(
        small_heap_backend.base_url, f"{location}/content", headers={"Range": f"bytes={last - CHUNK + 1}-"}
    )

    assert status == 206
    assert headers["content-range"] == f"bytes {last - CHUNK + 1}-{last}/{LARGE_VIDEO_BYTES}"
    assert digest(body) == digest((LARGE_VIDEO_BYTES // CHUNK - 1).to_bytes(8, "big") * (CHUNK // 8))
    assert "OutOfMemoryError" not in small_heap_backend.log()
