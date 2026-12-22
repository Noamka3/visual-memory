"""End-to-end: a video uploaded to the packaged backend jar can be found again through the catalog.

Real HTTP to the jar and the throwaway database (see conftest.py). Run with ``uv run pytest -m e2e``
after building the backend jar (see docs/TESTING.md).
"""

import json
import urllib.error
import urllib.request
import uuid

import pytest

from tests.e2e.conftest import RunningService
from tests.e2e.test_backend_video_upload_e2e import MP4_HEADER, multipart, upload

pytestmark = pytest.mark.e2e

TITLE = "הרצאה שנייה 🎬"


def get(base_url: str, path: str) -> tuple[int, dict[str, str], dict[str, object]]:
    request = urllib.request.Request(f"{base_url}{path}", method="GET")  # noqa: S310 (fixed local URL)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:  # noqa: S310
            return response.status, dict(response.headers), json.loads(response.read())
    except urllib.error.HTTPError as error:
        return error.code, dict(error.headers), json.loads(error.read())


def test_the_location_of_an_upload_leads_to_its_details_and_the_video_is_listed(backend: RunningService) -> None:
    content = MP4_HEADER + bytes(4096)
    status, headers, created = upload(backend.base_url, multipart(TITLE, "lecture.mp4", "video/mp4", content))
    assert status == 201
    location = headers["Location"]

    status, headers, details = get(backend.base_url, location)

    assert status == 200
    assert headers["Content-Type"].startswith("application/json")
    assert set(details) == {
        "videoId",
        "title",
        "status",
        "contentType",
        "sizeBytes",
        "durationMs",
        "createdAt",
        "playbackUrl",
        "latestJob",
    }
    assert details["videoId"] == created["videoId"]
    assert details["title"] == TITLE
    assert details["status"] == "UPLOADED"
    assert details["contentType"] == "video/mp4"
    assert details["sizeBytes"] == len(content)
    assert details["durationMs"] is None
    assert details["playbackUrl"] == f"{location}/content"
    assert details["latestJob"] == {"jobId": created["jobId"], "status": "PENDING"}

    status, _, page = get(backend.base_url, "/api/v1/videos?page=0&size=100")

    assert status == 200
    assert set(page) == {"items", "page", "size", "totalItems", "totalPages"}
    listed = [item for item in page["items"] if item["videoId"] == created["videoId"]]  # type: ignore[union-attr]
    assert len(listed) == 1
    assert listed[0] == {key: details[key] for key in listed[0]}
    assert "playbackUrl" not in listed[0]


def test_playback_is_not_available_before_the_content_endpoint_exists(backend: RunningService) -> None:
    _, headers, _ = upload(backend.base_url, multipart(TITLE, "clip.mp4", "video/mp4", MP4_HEADER + bytes(512)))
    _, _, details = get(backend.base_url, headers["Location"])

    status, headers, problem = get(backend.base_url, str(details["playbackUrl"]))

    assert status == 404
    assert headers["Content-Type"].startswith("application/problem+json")
    assert problem["code"] == "NOT_FOUND"


def test_unknown_and_invalid_ids_and_bad_paging_are_distinct_problem_details(backend: RunningService) -> None:
    for path, expected_status, expected_code in [
        (f"/api/v1/videos/{uuid.uuid4()}", 404, "VIDEO_NOT_FOUND"),
        ("/api/v1/videos/not-a-uuid", 400, "INVALID_VIDEO_ID"),
        ("/api/v1/videos?size=101", 400, "INVALID_PAGINATION"),
        ("/api/v1/videos?limit=5", 400, "UNEXPECTED_PARAMETER"),
    ]:
        status, headers, problem = get(backend.base_url, path)

        assert status == expected_status, path
        assert headers["Content-Type"].startswith("application/problem+json")
        assert problem["code"] == expected_code
