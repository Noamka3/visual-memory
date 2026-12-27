"""End-to-end: two videos from an empty catalog to playback, as one continuous scenario.

The other end-to-end modules share one database, so none of them can rely on an empty catalog.
This module starts its own database and storage directory: the packaged backend jar migrates the
empty database itself, and the test then follows two videos of different formats from upload to
playback. Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import json
import random
import uuid
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import NamedTuple

import pytest
from sqlalchemy import Engine, Row, create_engine, text

from tests.conftest import leaked_secrets, unused_local_port
from tests.e2e.conftest import (
    AI_SERVICE_DIR,
    RunningService,
    backend_jar,
    digest,
    log_events,
    non_event_lines,
    searchable_log,
    secrets_of,
)
from tests.e2e.video_api import MP4_HEADER, fetch, get, multipart, upload
from tests.integration.conftest import IsolatedDatabase, started_database

pytestmark = pytest.mark.e2e

# The smallest EBML header whose DocType is "webm"; the backend checks the container signature only.
WEBM_HEADER = bytes.fromhex("1a45dfa3 87 4282 84 7765626d")
VIDEOS = "/api/v1/videos"
MIGRATIONS_DIR = AI_SERVICE_DIR.parent / "backend" / "src" / "main" / "resources" / "db" / "migration"
EMPTY_PAGE = {"items": [], "page": 0, "size": 20, "totalItems": 0, "totalPages": 0}


@dataclass(frozen=True)
class Upload:
    title: str
    filename: str
    content_type: str
    extension: str
    content: bytes


# Sizes are not multiples of the storage buffer (64 KiB). Each video has its own random content,
# so a response that carries the other video's bytes does not pass.
FIRST = Upload("הרצאה ראשונה", "first.mp4", "video/mp4", "mp4", MP4_HEADER + random.Random(1).randbytes(300_001))
SECOND = Upload(
    "Second lecture", "second.webm", "video/webm", "webm", WEBM_HEADER + random.Random(2).randbytes(150_007)
)


@pytest.fixture(scope="module")
def clean_database() -> Iterator[IsolatedDatabase]:
    """A database that only this module's backend has ever connected to."""
    with started_database() as database:
        yield database


@pytest.fixture(scope="module")
def admin(clean_database: IsolatedDatabase) -> Iterator[Engine]:
    """Superuser connections, used only to read what the backend wrote."""
    engine = create_engine(clean_database.admin_url())
    yield engine
    engine.dispose()


@pytest.fixture(scope="module")
def clean_storage_dir(tmp_path_factory: pytest.TempPathFactory) -> Path:
    return tmp_path_factory.mktemp("lifecycle-video-storage")


@pytest.fixture(scope="module")
def clean_backend(
    clean_database: IsolatedDatabase, clean_storage_dir: Path, tmp_path_factory: pytest.TempPathFactory
) -> Iterator[RunningService]:
    """The packaged jar on the clean database; nothing listens where it expects the ai-service."""
    log_path = tmp_path_factory.mktemp("e2e-lifecycle") / "backend.log"
    with backend_jar(clean_database, unused_local_port(), clean_storage_dir, log_path) as service:
        yield service


def migration_versions() -> list[str]:
    """The versions of this checkout's migration files (whole numbers), in the order Flyway applies them."""
    versions = [path.name.removeprefix("V").split("__")[0] for path in MIGRATIONS_DIR.glob("V*__*.sql")]
    return sorted(versions, key=int)


def rows(admin: Engine, sql: str) -> list[Row]:
    with admin.connect() as connection:
        return list(connection.execute(text(sql)))


def upload_video(base_url: str, video: Upload) -> dict[str, object]:
    body = multipart(video.title, video.filename, video.content_type, video.content)
    status, headers, created = upload(base_url, body)
    assert status == 201
    assert created["status"] == "UPLOADED"
    assert headers["Location"] == f"{VIDEOS}/{created['videoId']}"
    return created


def assert_rows(admin: Engine, created: list[dict[str, object]]) -> None:
    """One video row and one PENDING job per upload, written at the same instant."""
    videos = rows(
        admin,
        "SELECT id, title, storage_key, content_type, size_bytes, duration_ms, status, created_at"
        " FROM core.videos ORDER BY created_at",
    )
    jobs = rows(
        admin,
        "SELECT id, video_id, status, submit_attempts, last_error, submitted_at,"
        " next_attempt_at, created_at, updated_at FROM core.ingestion_jobs ORDER BY created_at",
    )
    assert len(videos) == len(jobs) == len(created)
    for video, row, job, ids in zip((FIRST, SECOND), videos, jobs, created, strict=True):
        video_id = uuid.UUID(str(ids["videoId"]))
        written_at = row.created_at
        assert (row.id, row.title, row.storage_key, row.content_type, row.size_bytes, row.duration_ms, row.status) == (
            video_id,
            video.title,
            f"videos/{video_id}.{video.extension}",
            video.content_type,
            len(video.content),
            None,
            "UPLOADED",
        )
        assert (job.id, job.video_id, job.status, job.submit_attempts, job.last_error, job.submitted_at) == (
            uuid.UUID(str(ids["jobId"])),
            video_id,
            "PENDING",
            0,
            None,
            None,
        )
        assert (job.next_attempt_at, job.created_at, job.updated_at) == (written_at, written_at, written_at)


def stored_files(storage_dir: Path) -> dict[str, tuple[int, str]]:
    return {path.name: digest(path.read_bytes()) for path in (storage_dir / "videos").iterdir()}


def assert_catalog(base_url: str, created: list[dict[str, object]]) -> None:
    """Newest first, and every page of a one-item paging holds its own video."""
    first_id, second_id = (ids["videoId"] for ids in created)

    status, _, page = get(base_url, VIDEOS)

    assert status == 200
    assert [item["videoId"] for item in page["items"]] == [second_id, first_id]  # type: ignore[union-attr]
    assert {key: page[key] for key in ("page", "size", "totalItems", "totalPages")} == {
        "page": 0,
        "size": 20,
        "totalItems": 2,
        "totalPages": 1,
    }

    pages = [get(base_url, f"{VIDEOS}?page={number}&size=1")[2] for number in (0, 1, 2)]

    listed = [[item["videoId"] for item in page["items"]] for page in pages]  # type: ignore[union-attr]
    assert listed == [[second_id], [first_id], []]
    assert [(page["totalItems"], page["totalPages"]) for page in pages] == [(2, 2)] * 3


def assert_details_and_playback(base_url: str, video: Upload, ids: dict[str, object]) -> None:
    """The details lead to the playback address, which returns this video's own bytes."""
    size = len(video.content)
    status, _, details = get(base_url, f"{VIDEOS}/{ids['videoId']}")

    assert status == 200
    assert {key: value for key, value in details.items() if key != "createdAt"} == {
        "videoId": ids["videoId"],
        "title": video.title,
        "status": "UPLOADED",
        "contentType": video.content_type,
        "sizeBytes": size,
        "durationMs": None,
        "folderId": None,
        "playbackUrl": f"{VIDEOS}/{ids['videoId']}/content",
        "latestJob": {"jobId": ids["jobId"], "status": "PENDING"},
    }
    playback_url = str(details["playbackUrl"])

    status, headers, body = fetch(base_url, playback_url)

    assert status == 200
    assert headers["content-type"] == video.content_type
    assert headers["content-length"] == str(size)
    assert digest(body) == digest(video.content)

    status, headers, body = fetch(base_url, playback_url, method="HEAD")

    assert (status, headers["content-length"], body) == (200, str(size), b"")

    for first_byte, last_byte in ((0, 0), (65_000, 66_999), (size - 100, size - 1)):
        status, headers, body = fetch(base_url, playback_url, headers={"Range": f"bytes={first_byte}-{last_byte}"})
        assert status == 206
        assert headers["content-range"] == f"bytes {first_byte}-{last_byte}/{size}"
        assert digest(body) == digest(video.content[first_byte : last_byte + 1])

    status, headers, body = fetch(base_url, playback_url, headers={"Range": "bytes=-50"})

    assert status == 206
    assert headers["content-range"] == f"bytes {size - 50}-{size - 1}/{size}"
    assert digest(body) == digest(video.content[-50:])


def assert_invalid_requests_are_refused(base_url: str, video_id: object) -> None:
    for content_type, content, expected_status, expected_code in [
        ("text/plain", b"not a video", 415, "UNSUPPORTED_CONTENT_TYPE"),
        ("video/mp4", b"not a video, whatever the part says", 415, "UNRECOGNIZED_CONTENT"),
        ("video/mp4", SECOND.content, 400, "CONTENT_TYPE_MISMATCH"),
        ("video/mp4", b"", 400, "EMPTY_FILE"),
    ]:
        status, _, problem = upload(base_url, multipart("refused", "refused.mp4", content_type, content))
        assert (status, problem["code"]) == (expected_status, expected_code)

    unknown = uuid.uuid4()
    for path, headers, expected_status, expected_code in [
        (f"{VIDEOS}/{unknown}", {}, 404, "VIDEO_NOT_FOUND"),
        (f"{VIDEOS}/not-a-uuid", {}, 400, "INVALID_VIDEO_ID"),
        (f"{VIDEOS}?size=101", {}, 400, "INVALID_PAGINATION"),
        (f"{VIDEOS}/{unknown}/content", {}, 404, "VIDEO_NOT_FOUND"),
        (f"{VIDEOS}/{video_id}/content", {"Range": "bytes=999999999-"}, 416, "RANGE_NOT_SATISFIABLE"),
        (f"{VIDEOS}/{video_id}/content", {"Range": "bytes=10-5"}, 400, "INVALID_RANGE"),
    ]:
        status, _, body = fetch(base_url, path, headers=headers)
        assert (status, json.loads(body)["code"]) == (expected_status, expected_code), path


class PersistentState(NamedTuple):
    videos: list[Row]
    jobs: list[Row]
    stored_files: dict[str, tuple[int, str]]
    incoming: list[str]


def persistent_state(admin: Engine, storage_dir: Path) -> PersistentState:
    return PersistentState(
        rows(admin, "SELECT * FROM core.videos ORDER BY id"),
        rows(admin, "SELECT * FROM core.ingestion_jobs ORDER BY id"),
        stored_files(storage_dir),
        sorted(path.name for path in (storage_dir / ".incoming").iterdir()),
    )


def test_two_videos_from_an_empty_catalog_to_playback(
    clean_backend: RunningService, clean_database: IsolatedDatabase, clean_storage_dir: Path, admin: Engine
) -> None:
    base_url = clean_backend.base_url

    # The jar applied every migration of this checkout to the empty database, and the catalog starts empty.
    applied = rows(admin, "SELECT version, success FROM core.flyway_schema_history ORDER BY installed_rank")
    assert applied == [(version, True) for version in migration_versions()]
    assert applied != []
    assert get(base_url, VIDEOS)[2] == EMPTY_PAGE

    created = [upload_video(base_url, video) for video in (FIRST, SECOND)]

    assert_rows(admin, created)
    assert stored_files(clean_storage_dir) == {
        f"{ids['videoId']}.{video.extension}": digest(video.content)
        for video, ids in zip((FIRST, SECOND), created, strict=True)
    }
    assert_catalog(base_url, created)
    for video, ids in zip((FIRST, SECOND), created, strict=True):
        assert_details_and_playback(base_url, video, ids)

    # Requests that are refused leave the rows, the stored files and the temporary directory as they were.
    before = persistent_state(admin, clean_storage_dir)
    assert before.incoming == []
    assert_invalid_requests_are_refused(base_url, created[0]["videoId"])
    assert persistent_state(admin, clean_storage_dir) == before

    # The backend's sessions are all idle: its connection pool, with no transaction left open.
    activity = rows(admin, "SELECT state FROM pg_stat_activity WHERE usename = 'backend_app'")
    sessions = [state for (state,) in activity]
    assert sessions != []
    assert [state for state in sessions if state != "idle"] == []

    # The log holds no credential. Checked first, so that a failure below never prints one.
    log = clean_backend.log()
    leaked = leaked_secrets(searchable_log(log), secrets_of(clean_database))
    assert leaked == []

    # Every line the jar wrote is one JSON log event, and none was logged as a failure. The INFO
    # events show that levels are read the way the last check expects.
    assert non_event_lines(log) == []
    events = log_events(log)
    assert any(event.level == "INFO" for event in events)
    assert [event.message for event in events if event.level == "ERROR"] == []
