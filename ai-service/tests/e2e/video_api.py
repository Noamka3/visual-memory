"""HTTP helpers for the backend's video API, shared by the end-to-end modules."""

import http.client
import json
import select
import socket
import time
import urllib.error
import urllib.request
from collections.abc import Iterator
from contextlib import contextmanager
from urllib.parse import urlsplit

WAIT_SECONDS = 10
BOUNDARY = "e2e-boundary-3d8a"
# First bytes of an MP4 written by ffmpeg (ftyp isom); the rest is padding. The backend checks
# the container signature only; it does not decode the video in Phase 1.
MP4_HEADER = bytes.fromhex("00000020667479706973 6f6d0000020069736f6d69736f32617663316d703431")


def multipart(title: str, filename: str, content_type: str, content: bytes) -> bytes:
    return b"".join(
        [
            f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="title"\r\n\r\n'.encode(),
            title.encode(),
            f'\r\n--{BOUNDARY}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f"Content-Type: {content_type}\r\n\r\n".encode(),
            content,
            f"\r\n--{BOUNDARY}--\r\n".encode(),
        ]
    )


def upload(base_url: str, body: bytes) -> tuple[int, dict[str, str], dict[str, object]]:
    request = urllib.request.Request(
        f"{base_url}/api/v1/videos",
        data=body,
        method="POST",
        headers={"Content-Type": f"multipart/form-data; boundary={BOUNDARY}"},
    )
    return _json_response(request)


def is_every_place_taken(base_url: str) -> bool:
    """Asks with an upload that is never saved, because its title is empty."""
    return upload(base_url, multipart("", "a.mp4", "video/mp4", MP4_HEADER))[0] == 503


@contextmanager
def unfinished_uploads(base_url: str, count: int, stated_bytes: int = 1_000_000) -> Iterator[None]:
    """So many uploads that no other one fits, and none of them goes on.

    The backend ends them after a while (ARCHITECTURE §10.6).
    """
    address = urlsplit(base_url)
    beginning = (
        f"POST /api/v1/videos HTTP/1.1\r\nHost: {address.netloc}\r\nContent-Length: {stated_bytes}\r\n"
        f"Content-Type: multipart/form-data; boundary={BOUNDARY}\r\n\r\n--{BOUNDARY}\r\n"
    ).encode()
    connections: list[socket.socket] = []

    def begin() -> None:
        connection = socket.create_connection((address.hostname, address.port), timeout=60)
        connections.append(connection)
        connection.sendall(beginning)

    try:
        for _ in range(count):
            begin()
        deadline = time.monotonic() + WAIT_SECONDS
        while True:
            is_full = is_every_place_taken(base_url)
            # An answer is a refusal: the question itself, or an earlier upload, had the last place.
            answered, _, _ = select.select(connections, [], [], 0.05)
            if is_full and not answered:
                break
            if time.monotonic() > deadline:
                raise RuntimeError("the backend still accepts uploads")
            for connection in answered:
                connections.remove(connection)
                connection.close()
                begin()
        yield
    finally:
        for connection in connections:
            connection.close()


def get(base_url: str, path: str) -> tuple[int, dict[str, str], dict[str, object]]:
    request = urllib.request.Request(f"{base_url}{path}", method="GET")
    return _json_response(request)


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


def _json_response(request: urllib.request.Request) -> tuple[int, dict[str, str], dict[str, object]]:
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return response.status, dict(response.headers), json.loads(response.read())
    except urllib.error.HTTPError as error:
        return error.code, dict(error.headers), json.loads(error.read())
