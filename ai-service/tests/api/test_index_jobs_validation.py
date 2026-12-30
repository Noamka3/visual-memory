"""Requests that are refused before the database is needed. The database of these tests is unreachable."""

import json
import logging
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from app.main import MAX_REQUEST_BODY_BYTES
from tests.conftest import UNIT_TEST_PASSWORD, leaked_secrets

VIDEO_ID = "6b8f3c1e-0d5a-4c1b-9a53-2f1f0f6f7a10"
OTHER_VIDEO_ID = "11111111-2222-4333-8444-555555555555"
MARKER = "text-sent-by-the-client"


def valid_request() -> dict[str, object]:
    return {"jobId": str(uuid4()), "videoId": VIDEO_ID, "storageKey": f"videos/{VIDEO_ID}.mp4"}


@pytest.mark.parametrize(
    "changes",
    [
        pytest.param({"jobId": MARKER}, id="job id is not a UUID"),
        pytest.param({"videoId": None}, id="video id is missing"),
        pytest.param({"storageKey": f"../../{MARKER}"}, id="path outside the storage"),
        pytest.param({"storageKey": f"/etc/{MARKER}"}, id="absolute path"),
        pytest.param({"storageKey": f"videos/{VIDEO_ID}.exe"}, id="file type that is not a video"),
        pytest.param({"storageKey": f"videos/{VIDEO_ID}.mp4\n"}, id="line break after the key"),
        pytest.param({"storageKey": f"videos/{OTHER_VIDEO_ID}.mp4"}, id="file of another video"),
        pytest.param({MARKER: "x"}, id="unknown field"),
    ],
)
def test_an_invalid_request_is_refused_without_repeating_it(client: TestClient, changes: dict[str, object]) -> None:
    response = client.post("/v1/index-jobs", json={**valid_request(), **changes})

    assert response.status_code == 400
    assert response.headers["content-type"] == "application/problem+json"
    assert response.json() == {
        "title": "Bad Request",
        "status": 400,
        "detail": "The request is not valid.",
        "code": "INVALID_REQUEST",
    }


@pytest.mark.parametrize("headers", [{"content-type": "text/plain"}, {}], ids=["text", "no content type"])
def test_a_body_that_is_not_declared_as_json_is_refused(client: TestClient, headers: dict[str, str]) -> None:
    """A web page may send these to a local address without asking for permission; JSON it may not."""
    body = json.dumps(valid_request()).encode()

    response = client.post("/v1/index-jobs", content=body, headers=headers)

    assert response.status_code == 400


def test_a_body_that_is_too_large_is_refused(client: TestClient) -> None:
    """The framework refuses it before our own code runs, with a short text of its own."""
    too_large = b"x" * (MAX_REQUEST_BODY_BYTES + 1)

    declared_size = client.post("/v1/index-jobs", content=too_large, headers={"content-type": "application/json"})
    hidden_size = client.post("/v1/index-jobs", content=iter([too_large]), headers={"content-type": "application/json"})

    assert (declared_size.status_code, hidden_size.status_code) == (413, 413)


@pytest.mark.parametrize("path", ["", "/thumbnail"], ids=["state", "thumbnail"])
def test_an_invalid_job_id_in_the_address_is_refused(client: TestClient, path: str) -> None:
    response = client.get(f"/v1/index-jobs/{MARKER}{path}")

    assert (response.status_code, response.json()["code"]) == (400, "INVALID_REQUEST")
    assert MARKER not in response.text


def test_an_unreachable_database_is_reported_without_details(
    client: TestClient, caplog: pytest.LogCaptureFixture
) -> None:
    with caplog.at_level(logging.INFO):
        response = client.post("/v1/index-jobs", json=valid_request())

    assert (response.status_code, response.json()["code"]) == (503, "DATABASE_UNAVAILABLE")
    assert response.headers["content-type"] == "application/problem+json"
    messages = [record.getMessage() for record in caplog.records if record.name.startswith("app.")]
    assert messages == ["Database error: OperationalError, SQLSTATE None"]
    assert leaked_secrets(response.text + caplog.text, (UNIT_TEST_PASSWORD, VIDEO_ID)) == []


@pytest.mark.parametrize("path", ["", "/thumbnail"], ids=["state", "thumbnail"])
def test_a_question_without_a_database_is_answered_as_a_temporary_problem(client: TestClient, path: str) -> None:
    response = client.get(f"/v1/index-jobs/{uuid4()}{path}")

    assert (response.status_code, response.json()["code"]) == (503, "DATABASE_UNAVAILABLE")


def test_an_address_that_does_not_exist_is_told_from_an_unknown_job(client: TestClient) -> None:
    response = client.get(f"/v1/index-jobs/{uuid4()}/picture")

    assert (response.status_code, response.json()["code"]) == (404, "NOT_FOUND")


def test_every_answer_of_the_job_api_is_documented(client: TestClient) -> None:
    paths = client.get("/openapi.json").json()["paths"]

    assert paths["/v1/index-jobs"]["post"]["responses"].keys() == {"202", "4XX", "409", "503"}
    assert paths["/v1/index-jobs/{job_id}"]["get"]["responses"].keys() == {"200", "4XX", "404", "503"}
    thumbnail_responses = paths["/v1/index-jobs/{job_id}/thumbnail"]["get"]["responses"]
    assert thumbnail_responses.keys() == {"200", "4XX", "404", "503"}
    assert thumbnail_responses["200"]["content"].keys() == {"image/jpeg"}
