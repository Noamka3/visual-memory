"""End-to-end: a video uploaded to the packaged backend jar is stored and recorded.

Real HTTP to the jar, the isolated video storage directory and the throwaway database (see
conftest.py). Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import uuid
from pathlib import Path

import pytest
from sqlalchemy import create_engine, text

from tests.e2e.conftest import RunningService, digest
from tests.e2e.video_api import MP4_HEADER, multipart, upload
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

TITLE = "הרצאה ראשונה"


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
