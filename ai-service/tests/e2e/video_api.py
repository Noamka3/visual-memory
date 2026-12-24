"""HTTP helpers for the backend's video API, shared by the end-to-end modules."""

import http.client
import json
import urllib.error
import urllib.request
from urllib.parse import urlsplit

BOUNDARY = "e2e-boundary-3d8a"
# First bytes of an MP4 written by ffmpeg (ftyp isom); the rest is padding. The backend checks
# the container signature only; it does not decode the video in Phase 1.
MP4_HEADER = bytes.fromhex("00000020667479706973" "6f6d0000020069736f6d69736f32617663316d703431")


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
    request = urllib.request.Request(  # noqa: S310 (fixed local URL)
        f"{base_url}/api/v1/videos",
        data=body,
        method="POST",
        headers={"Content-Type": f"multipart/form-data; boundary={BOUNDARY}"},
    )
    return _json_response(request)


def get(base_url: str, path: str) -> tuple[int, dict[str, str], dict[str, object]]:
    request = urllib.request.Request(f"{base_url}{path}", method="GET")  # noqa: S310 (fixed local URL)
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
        with urllib.request.urlopen(request, timeout=30) as response:  # noqa: S310
            return response.status, dict(response.headers), json.loads(response.read())
    except urllib.error.HTTPError as error:
        return error.code, dict(error.headers), json.loads(error.read())
