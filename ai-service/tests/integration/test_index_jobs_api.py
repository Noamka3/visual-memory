"""The job API with a real database."""

import logging
from collections.abc import Iterator
from datetime import UTC, datetime
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import Engine, text

from app.main import create_app
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.integration


@pytest.fixture
def client(migrated_database: IsolatedDatabase, admin_engine: Engine) -> Iterator[TestClient]:
    with TestClient(create_app(migrated_database.ai_settings())) as test_client:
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
    }


def test_an_unknown_job_is_not_found(client: TestClient) -> None:
    response = client.get(f"/v1/index-jobs/{uuid4()}")

    assert (response.status_code, response.json()["code"]) == (404, "JOB_NOT_FOUND")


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
