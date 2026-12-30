"""The job API with a real database."""

import logging
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from threading import Event
from uuid import UUID, uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import Engine, delete, text
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import ThumbnailRow
from app.indexing.thumbnail_maker import MAX_JPEG_BYTES
from app.main import create_app
from app.repositories.thumbnail_repository import ThumbnailRepository
from tests.conftest import THIS_COMPUTER
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.integration


@pytest.fixture
def client(migrated_database: IsolatedDatabase, admin_engine: Engine) -> Iterator[TestClient]:
    with TestClient(create_app(migrated_database.ai_settings()), base_url=THIS_COMPUTER) as test_client:
        yield test_client
    with admin_engine.begin() as connection:
        connection.execute(text("DELETE FROM retrieval.index_jobs"))


def new_request() -> dict[str, str]:
    video_id = str(uuid4())
    return {"jobId": str(uuid4()), "videoId": video_id, "storageKey": f"videos/{video_id}.webm"}


def stored_jobs(engine: Engine) -> list[tuple[str, str, str]]:
    query = text("SELECT id::text, video_id::text, storage_key FROM retrieval.index_jobs")
    with engine.connect() as connection:
        return [tuple(row) for row in connection.execute(query)]


def test_a_job_is_stored_and_accepted(client: TestClient, admin_engine: Engine) -> None:
    request = new_request()

    response = client.post("/v1/index-jobs", json=request)

    assert response.status_code == 202
    assert response.json() == {
        "jobId": request["jobId"],
        "status": "QUEUED",
        "currentStep": None,
        "durationMs": None,
        "error": None,
    }
    assert stored_jobs(admin_engine) == [(request["jobId"], request["videoId"], request["storageKey"])]


def test_sending_a_job_again_answers_with_its_present_state(client: TestClient, admin_engine: Engine) -> None:
    request = new_request()
    client.post("/v1/index-jobs", json=request)
    with admin_engine.begin() as connection:
        connection.execute(
            text("UPDATE retrieval.index_jobs SET status = 'RUNNING', started_at = :now, current_step = 'probe'"),
            {"now": datetime.now(UTC)},
        )

    response = client.post("/v1/index-jobs", json=request)

    assert response.status_code == 202
    assert response.json()["status"] == "RUNNING"
    assert response.json()["currentStep"] == "probe"
    assert len(stored_jobs(admin_engine)) == 1


def test_a_known_job_id_with_another_video_is_a_conflict(client: TestClient, admin_engine: Engine) -> None:
    first = new_request()
    client.post("/v1/index-jobs", json=first)

    response = client.post("/v1/index-jobs", json={**new_request(), "jobId": first["jobId"]})

    assert (response.status_code, response.json()["code"]) == (409, "JOB_CONFLICT")
    assert stored_jobs(admin_engine) == [(first["jobId"], first["videoId"], first["storageKey"])]


def test_a_known_job_id_with_another_file_is_a_conflict(client: TestClient) -> None:
    request = new_request()
    client.post("/v1/index-jobs", json=request)

    response = client.post("/v1/index-jobs", json={**request, "storageKey": f"videos/{request['videoId']}.mp4"})

    assert (response.status_code, response.json()["code"]) == (409, "JOB_CONFLICT")


def test_the_state_of_a_job_can_be_asked(client: TestClient, admin_engine: Engine) -> None:
    request = new_request()
    client.post("/v1/index-jobs", json=request)
    with admin_engine.begin() as connection:
        connection.execute(
            text(
                "UPDATE retrieval.index_jobs SET status = 'FAILED', current_step = 'probe', error_message = 'Damaged.'"
            )
        )

    response = client.get(f"/v1/index-jobs/{request['jobId']}")

    assert response.status_code == 200
    assert response.json() == {
        "jobId": request["jobId"],
        "status": "FAILED",
        "currentStep": "probe",
        "durationMs": None,
        "error": "Damaged.",
        "videoId": request["videoId"],
        "hasThumbnail": False,
    }


@pytest.mark.parametrize("path", ["", "/thumbnail"], ids=["state", "thumbnail"])
def test_an_unknown_job_is_not_found(client: TestClient, path: str) -> None:
    response = client.get(f"/v1/index-jobs/{uuid4()}{path}")

    assert (response.status_code, response.json()["code"]) == (404, "JOB_NOT_FOUND")


# --- The thumbnail ---------------------------------------------------------------------------------


def made_up_jpeg(size: int, filling: bytes = b"a") -> bytes:
    return b"\xff\xd8\xff" + filling * (size - 5) + b"\xff\xd9"


@pytest.fixture
def job_id(client: TestClient) -> UUID:
    request = new_request()
    client.post("/v1/index-jobs", json=request)
    return UUID(request["jobId"])


def save_thumbnail(sessions: sessionmaker[Session], job_id: UUID, jpeg: bytes) -> None:
    with sessions.begin() as session:
        ThumbnailRepository(session).save(job_id, jpeg)


def test_a_job_without_a_thumbnail_is_told_from_an_unknown_job(client: TestClient, job_id: UUID) -> None:
    response = client.get(f"/v1/index-jobs/{job_id}/thumbnail")

    assert (response.status_code, response.json()["code"]) == (404, "THUMBNAIL_NOT_AVAILABLE")
    assert response.headers["content-type"] == "application/problem+json"


@pytest.mark.parametrize("size", [5, MAX_JPEG_BYTES], ids=["smallest", "largest"])
def test_the_thumbnail_is_announced_and_sent_as_it_was_saved(
    client: TestClient, sessions: sessionmaker[Session], job_id: UUID, size: int
) -> None:
    jpeg = made_up_jpeg(size)
    save_thumbnail(sessions, job_id, jpeg)

    state = client.get(f"/v1/index-jobs/{job_id}").json()
    response = client.get(f"/v1/index-jobs/{job_id}/thumbnail")

    assert state["hasThumbnail"] is True
    assert (response.status_code, response.headers["content-type"]) == (200, "image/jpeg")
    assert response.headers["content-length"] == str(size)
    is_the_same = response.content == jpeg  # a failed comparison of 1 MB would be printed
    assert is_the_same


def test_only_the_thumbnail_of_the_job_itself_is_sent(
    client: TestClient, sessions: sessionmaker[Session], job_id: UUID
) -> None:
    other = new_request()
    client.post("/v1/index-jobs", json=other)
    save_thumbnail(sessions, UUID(other["jobId"]), made_up_jpeg(100))

    assert client.get(f"/v1/index-jobs/{job_id}").json()["hasThumbnail"] is False
    assert client.get(f"/v1/index-jobs/{job_id}/thumbnail").status_code == 404


def test_a_thumbnail_that_disappears_after_it_was_announced_is_not_available(
    client: TestClient, sessions: sessionmaker[Session], job_id: UUID
) -> None:
    save_thumbnail(sessions, job_id, made_up_jpeg(100))
    assert client.get(f"/v1/index-jobs/{job_id}").json()["hasThumbnail"] is True
    with sessions.begin() as session:
        session.execute(delete(ThumbnailRow))

    response = client.get(f"/v1/index-jobs/{job_id}/thumbnail")

    assert (response.status_code, response.json()["code"]) == (404, "THUMBNAIL_NOT_AVAILABLE")


def test_a_thumbnail_that_is_replaced_meanwhile_is_always_a_whole_one(
    client: TestClient, sessions: sessionmaker[Session], job_id: UUID
) -> None:
    """A repeated attempt of a job replaces its picture."""
    first, second = made_up_jpeg(MAX_JPEG_BYTES, b"a"), made_up_jpeg(400_000, b"b")
    save_thumbnail(sessions, job_id, first)
    is_over = Event()

    def replace_again_and_again() -> int:
        replacements = 0
        while not is_over.is_set():
            save_thumbnail(sessions, job_id, second if replacements % 2 == 0 else first)
            replacements += 1
        return replacements

    with ThreadPoolExecutor(1) as other_worker:
        replacing = other_worker.submit(replace_again_and_again)
        try:
            received = [client.get(f"/v1/index-jobs/{job_id}/thumbnail").content for _ in range(60)]
        finally:
            is_over.set()

    names = {first: "first", second: "second"}
    assert {names.get(jpeg, "neither") for jpeg in received} == {"first", "second"}
    assert replacing.result() > 10


def test_a_database_refusal_never_shows_the_refused_values(
    client: TestClient, admin_engine: Engine, caplog: pytest.LogCaptureFixture
) -> None:
    """PostgreSQL's own message quotes the whole row, so the message is neither answered nor logged."""
    request = new_request()
    with admin_engine.begin() as connection:
        connection.execute(text("ALTER TABLE retrieval.index_jobs ADD CONSTRAINT refuse_all CHECK (false)"))
    try:
        with caplog.at_level(logging.INFO):
            response = client.post("/v1/index-jobs", json=request)
    finally:
        with admin_engine.begin() as connection:
            connection.execute(text("ALTER TABLE retrieval.index_jobs DROP CONSTRAINT refuse_all"))

    assert (response.status_code, response.json()["code"]) == (500, "INTERNAL_ERROR")
    assert request["videoId"] not in response.text
    assert request["videoId"] not in caplog.text
    assert "Database error: IntegrityError, SQLSTATE 23514" in caplog.text
