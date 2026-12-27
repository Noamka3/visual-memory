from fastapi.testclient import TestClient

from tests.conftest import UNIT_TEST_PASSWORD


def test_health_returns_up(client: TestClient) -> None:
    response = client.get("/health")

    assert response.status_code == 200
    assert response.headers["content-type"] == "application/json"
    assert response.json() == {"status": "UP", "service": "ai-service"}


def test_liveness_stays_up_when_database_is_unreachable(client: TestClient) -> None:
    assert client.get("/health/ready").status_code == 503

    assert client.get("/health").status_code == 200


def test_readiness_returns_503_without_error_details_when_database_is_unreachable(client: TestClient) -> None:
    response = client.get("/health/ready")

    assert response.status_code == 503
    assert response.json() == {"status": "DOWN", "checks": {"database": "DOWN"}}
    assert UNIT_TEST_PASSWORD not in response.text


def test_health_endpoints_are_documented_in_openapi(client: TestClient) -> None:
    paths = client.get("/openapi.json").json()["paths"]

    assert "get" in paths["/health"]
    assert "get" in paths["/health/ready"]


def test_readiness_documents_up_and_down_answers_with_its_schema(client: TestClient) -> None:
    document = client.get("/openapi.json").json()
    responses = document["paths"]["/health/ready"]["get"]["responses"]
    readiness_schema = document["components"]["schemas"]["ReadinessResponse"]

    assert {"200", "503"} <= responses.keys()
    for status_code in ("200", "503"):
        schema = responses[status_code]["content"]["application/json"]["schema"]
        assert schema == {"$ref": "#/components/schemas/ReadinessResponse"}
    assert readiness_schema["properties"]["status"]["enum"] == ["UP", "DOWN"]
    assert readiness_schema["properties"]["checks"]["additionalProperties"]["enum"] == ["UP", "DOWN"]


def test_unknown_route_returns_404(client: TestClient) -> None:
    response = client.get("/does-not-exist")

    assert response.status_code == 404
    assert response.headers["content-type"] == "application/problem+json"
    assert response.json()["code"] == "NOT_FOUND"
