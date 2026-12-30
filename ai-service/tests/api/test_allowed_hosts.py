"""Only requests for our own host names reach the application (docs/ARCHITECTURE.md, Section 11.3)."""

import pytest
from fastapi.testclient import TestClient

from app.core.config import Settings
from app.main import create_app
from tests.conftest import THIS_COMPUTER

JOB = "/v1/index-jobs/5a1f0c1e-7b52-4b5e-9d5e-2f1d3c4b5a69"


@pytest.mark.parametrize("host", ["localhost", "LOCALHOST:8000", "127.0.0.1", "127.0.0.1:8000", "[::1]", "[::1]:8000"])
def test_the_names_of_this_computer_are_accepted_with_any_port(client: TestClient, host: str) -> None:
    assert client.get("/health", headers={"Host": host}).status_code == 200


@pytest.mark.parametrize(
    "host",
    [
        *["attacker.example", "attacker.example:8000", "localhost.attacker.example", "localhost.", "127.1"],
        *["0.0.0.0", "", " ", "localhost:", "localhost:abc", "::1", "[::1", "localhost, attacker.example"],
        *["user@localhost", "localhost/path"],
    ],
)
@pytest.mark.parametrize("path", ["/health", "/docs", "/openapi.json", JOB, "/unknown"])
def test_every_other_host_is_refused_whatever_is_asked(client: TestClient, host: str, path: str) -> None:
    response = client.get(path, headers={"Host": host})

    assert (response.status_code, response.text) == (400, "Invalid host header")


def test_forwarded_headers_do_not_help(client: TestClient) -> None:
    headers = {"Host": "attacker.example", "X-Forwarded-Host": "localhost", "Forwarded": "host=localhost"}

    assert client.get("/health", headers=headers).status_code == 400


def test_a_foreign_name_is_never_redirected(settings: Settings) -> None:
    """The middleware would send example.org to www.example.org by itself."""
    with_www = settings.model_copy(update={"ai_service_allowed_hosts": ("www.example.org",)})

    with TestClient(create_app(with_www), base_url=THIS_COMPUTER, follow_redirects=False) as client:
        assert client.get("/health", headers={"Host": "example.org"}).status_code == 400
        assert client.get("/health", headers={"Host": "www.example.org"}).status_code == 200
        assert client.get("/health", headers={"Host": "localhost"}).status_code == 400, "a list replaces the default"
