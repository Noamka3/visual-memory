"""End-to-end: a video uploaded to the packaged backend jar is stored and recorded.

Real HTTP to the jar, the isolated video storage directory and the throwaway database (see
conftest.py). Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import json
import urllib.error
import urllib.request
import uuid
from pathlib import Path

import pytest
from sqlalchemy import create_engine, text

from tests.e2e.conftest import RunningService, digest
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

BOUNDARY = "e2e-boundary-3d8a"
# First bytes of an MP4 written by ffmpeg (ftyp isom); the rest is padding. The backend checks
# the container signature only; it does not decode the video in Phase 1.
MP4_HEADER = bytes.fromhex("00000020667479706973" "6f6d0000020069736f6d69736f32617663316d703431")
TITLE = "הרצאה ראשונה"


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
    try:
        with urllib.request.urlopen(request, timeout=30) as response:  # noqa: S310
            return response.status, dict(response.headers), json.loads(response.read())
    except urllib.error.HTTPError as error:
        return error.code, dict(error.headers), json.loads(error.read())


def test_an_uploaded_video_is_stored_and_both_rows_are_created(
    backend: RunningService, video_storage_dir: Path, isolated_database: IsolatedDatabase
) -> None:
    content = MP4_HEADER + bytes(8192)

    status, headers, body = upload(backend.base_url, multipart(TITLE, "lecture.mp4", "video/mp4", content))

    assert status == 201
    video_id = uuid.UUID(str(body["videoId"]))
    job_id = uuid.UUID(str(body["jobId"]))
    assert body["status"] == "UPLOADED"
    assert headers["Location"] == f"/api/v1/videos/{video_id}"

    engine = create_engine(isolated_database.admin_url())
    try:
        with engine.connect() as connection:
            video = connection.execute(
                text("SELECT title, storage_key, content_type, size_bytes FROM core.videos WHERE id = :id"),
                {"id": video_id},
            ).one()
            job = connection.execute(
                text("SELECT video_id, status FROM core.ingestion_jobs WHERE id = :id"), {"id": job_id}
            ).one()
    finally:
        engine.dispose()

    assert video.title == TITLE
    assert video.content_type == "video/mp4"
    assert video.size_bytes == len(content)
    assert digest((video_storage_dir / video.storage_key).read_bytes()) == digest(content)
    assert job.video_id == video_id
    assert job.status == "PENDING"
    assert list((video_storage_dir / ".incoming").iterdir()) == []


def test_a_rejected_upload_is_a_problem_detail_and_stores_nothing(
    backend: RunningService, video_storage_dir: Path
) -> None:
    stored_before = sorted((video_storage_dir / "videos").iterdir())

    status, headers, body = upload(backend.base_url, multipart(TITLE, "notes.txt", "text/plain", b"not a video"))

    assert status == 415
    assert headers["Content-Type"].startswith("application/problem+json")
    assert body["code"] == "UNSUPPORTED_CONTENT_TYPE"
    assert sorted((video_storage_dir / "videos").iterdir()) == stored_before
    assert list((video_storage_dir / ".incoming").iterdir()) == []
