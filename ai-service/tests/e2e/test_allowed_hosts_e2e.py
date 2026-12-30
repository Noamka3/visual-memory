"""End-to-end: no service answers a request for a host name that is not its own (DNS rebinding).

A website can let its own name point to 127.0.0.1. To the browser, a service on this computer then belongs
to that website. Only the Host header tells such a request apart, so it is sent here byte by byte.
Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import json
import socket
from collections.abc import Iterator
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import pytest
from sqlalchemy import Engine, text
from sqlalchemy.orm import Session, sessionmaker

from tests.conftest import unused_local_port
from tests.e2e.conftest import (
    FRONTEND_DIR,
    FRONTEND_STARTUP_SECONDS,
    RunningService,
    ai_service,
    backend_jar,
    base_environment,
    http_get,
    running,
    secrets_of,
    vite_command,
    wait_until_up,
)
from tests.e2e.video_api import BOUNDARY, MP4_HEADER, multipart, upload
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

FOREIGN = "attacker.example"
VIDEOS = "/api/v1/videos"
JOBS = "/v1/index-jobs"


def ask(base_url: str, request_line: str, *headers: str, body: bytes = b"") -> tuple[int, str]:
    """Sends exactly these lines, which no HTTP library would do, and returns the status and the answer."""
    address = urlsplit(base_url)
    lines = [request_line, *headers, f"Content-Length: {len(body)}", "Connection: close", "", ""]
    with socket.create_connection((address.hostname, address.port), timeout=15) as connection:
        connection.sendall("\r\n".join(lines).encode("latin-1") + body)
        answer = b""
        while chunk := connection.recv(65_536):
            answer += chunk
    return int(answer.split(b" ", 2)[1]), answer.decode("utf-8", "replace")


@pytest.fixture
def running_ai_service(
    ai_service_sessions: sessionmaker[Session], isolated_database: IsolatedDatabase, tmp_path: Path
) -> Iterator[RunningService]:
    database = isolated_database
    log = tmp_path / "ai-service.log"
    with ai_service(unused_local_port(), database.host, database.port, database, log) as service:
        yield service


# Every form in which a request can miss our own name. "{port}" is the real port of the service.
REFUSED_HOSTS = {
    "a foreign name": ["Host: attacker.example:{port}"],
    "our name inside a foreign one": ["Host: localhost.attacker.example"],
    "an empty value": ["Host: "],
    "no host at all": [],
    "two hosts": ["Host: localhost", "Host: attacker.example"],
    "two hosts in one": ["Host: localhost, attacker.example"],
    "not a port": ["Host: localhost:abc"],
    "every network": ["Host: 0.0.0.0"],
    "a forwarded name": ["Host: attacker.example", "X-Forwarded-Host: localhost", "Forwarded: host=localhost"],
}
OWN_HOSTS = ["localhost", "LOCALHOST:{port}", "127.0.0.1:{port}", "127.0.0.1:5173", "[::1]", "[::1]:{port}"]


@pytest.mark.parametrize("service", ["backend", "running_ai_service"])
def test_only_our_own_names_are_answered(service: str, request: pytest.FixtureRequest) -> None:
    url = request.getfixturevalue(service).base_url
    path = "/actuator/health/liveness" if service == "backend" else "/health"
    port = str(urlsplit(url).port)

    refused = {
        form: ask(url, f"GET {path} HTTP/1.1", *[line.replace("{port}", port) for line in lines])[0]
        for form, lines in REFUSED_HOSTS.items()
    }
    refused["no host in HTTP/1.0"] = ask(url, f"GET {path} HTTP/1.0")[0]
    accepted = {
        host: ask(url, f"GET {path} HTTP/1.1", f"Host: {host.replace('{port}', port)}")[0] for host in OWN_HOSTS
    }

    assert refused == dict.fromkeys(refused, 400)
    assert accepted == dict.fromkeys(accepted, 200)


def test_a_foreign_name_reaches_no_video(backend: RunningService, video_storage_dir: Path) -> None:
    content = MP4_HEADER + bytes(5000)
    video_id = upload(backend.base_url, multipart("Private lecture", "lecture.mp4", "video/mp4", content))[2]["videoId"]
    files_before = sorted(video_storage_dir.rglob("*"))
    body = multipart("Planted", "planted.mp4", "video/mp4", content)

    answers = [
        ask(backend.base_url, f"GET {VIDEOS} HTTP/1.1", f"Host: {FOREIGN}"),
        ask(backend.base_url, f"GET {VIDEOS}/{video_id}/content HTTP/1.1", f"Host: {FOREIGN}"),
        # As a program without the headers of a browser, so that only the name can be the reason.
        ask(backend.base_url, f"DELETE {VIDEOS}/{video_id} HTTP/1.1", f"Host: {FOREIGN}"),
        ask(
            backend.base_url,
            f"POST {VIDEOS} HTTP/1.1",
            f"Host: {FOREIGN}",
            f"Content-Type: multipart/form-data; boundary={BOUNDARY}",
            body=body,
        ),
    ]

    assert [status for status, _ in answers] == [400] * len(answers)
    assert all('"code":"BAD_REQUEST"' in answer for _, answer in answers)
    assert [answer for _, answer in answers if "Private lecture" in answer or FOREIGN in answer] == []
    assert http_get(f"{backend.base_url}{VIDEOS}/{video_id}").status == 200
    assert sorted(video_storage_dir.rglob("*")) == files_before


@pytest.mark.parametrize(
    ("path", "headers", "status"),
    [
        (VIDEOS, [f"Host: {FOREIGN}"], 400),
        (VIDEOS, ["Host: localhost", "Sec-Fetch-Site: cross-site"], 403),
        # Tomcat itself refuses this path, before any filter runs.
        ("/WEB-INF/x", ["Host: localhost", "Sec-Fetch-Site: cross-site"], 404),
    ],
    ids=["a foreign name", "another website", "a path that Tomcat refuses"],
)
def test_a_refused_upload_is_not_received_first(
    backend: RunningService, video_storage_dir: Path, path: str, headers: list[str], status: int
) -> None:
    """Otherwise any website could fill the disk with uploads that are refused only at their end."""
    address = urlsplit(backend.base_url)
    head = [
        f"POST {path} HTTP/1.1",
        *headers,
        f"Content-Type: multipart/form-data; boundary={BOUNDARY}",
        "Content-Length: 500000000",
        "",
        "",
    ]
    beginning = multipart("Planted", "planted.mp4", "video/mp4", MP4_HEADER + bytes(300_000))[:200_000]

    with socket.create_connection((address.hostname, address.port), timeout=10) as connection:
        connection.sendall("\r\n".join(head).encode("latin-1") + beginning)
        # Most of the body is still missing, so only a backend that does not wait for it can answer.
        answer = connection.recv(65_536).decode("utf-8", "replace")

    assert int(answer.split(" ", 2)[1]) == status
    assert "application/problem+json" in answer
    assert list((video_storage_dir / ".requests").iterdir()) == []


def test_a_foreign_name_adds_no_job(running_ai_service: RunningService, admin_engine: Engine) -> None:
    def add_job(host: str) -> int:
        video_id = uuid4()
        job = {"jobId": str(uuid4()), "videoId": str(video_id), "storageKey": f"videos/{video_id}.mp4"}
        headers = (f"Host: {host}", "Content-Type: application/json")
        return ask(running_ai_service.base_url, f"POST {JOBS} HTTP/1.1", *headers, body=json.dumps(job).encode())[0]

    def jobs() -> int:
        with admin_engine.connect() as connection:
            return connection.execute(text("SELECT count(*) FROM retrieval.index_jobs")).scalar_one()

    before = jobs()
    assert (add_job(FOREIGN), jobs()) == (400, before)
    assert (add_job("localhost"), jobs()) == (202, before + 1), "the same request with our own name is accepted"


def test_the_built_frontend_refuses_a_foreign_name(frontend_url: str) -> None:
    for path in ("/", VIDEOS):
        assert ask(frontend_url, f"GET {path} HTTP/1.1", f"Host: {FOREIGN}")[0] == 403
        assert ask(frontend_url, f"GET {path} HTTP/1.1", "Host: localhost")[0] == 200


def test_the_development_server_refuses_a_foreign_name(
    backend: RunningService, isolated_database: IsolatedDatabase, tmp_path: Path
) -> None:
    port = unused_local_port()
    url = f"http://127.0.0.1:{port}"
    with running(
        [*vite_command(), "--port", str(port)],
        cwd=FRONTEND_DIR,
        env=base_environment() | {"BACKEND_URL": backend.base_url},
        log_path=tmp_path / "vite.log",
        secrets=secrets_of(isolated_database),
    ) as process:
        wait_until_up(url, FRONTEND_STARTUP_SECONDS, process)
        for path in ("/", VIDEOS):
            assert ask(url, f"GET {path} HTTP/1.1", f"Host: {FOREIGN}")[0] == 403
            assert ask(url, f"GET {path} HTTP/1.1", "Host: localhost")[0] == 200


@pytest.mark.parametrize("lazy", ["false", "true"])
@pytest.mark.parametrize("allowed", ["", "*"])
def test_a_list_that_names_no_host_stops_the_start(
    isolated_database: IsolatedDatabase, tmp_path: Path, allowed: str, lazy: str
) -> None:
    environment = {"BACKEND_ALLOWED_HOSTS": allowed, "SPRING_MAIN_LAZY_INITIALIZATION": lazy}
    log = tmp_path / "backend.log"
    with (
        pytest.raises(RuntimeError, match="process exited with code 1"),
        backend_jar(isolated_database, unused_local_port(), tmp_path / "storage", log, environment=environment),
    ):
        pass
    is_explained = "BACKEND_ALLOWED_HOSTS (app.allowed-hosts) must be a list of host names" in log.read_text("utf-8")
    assert is_explained
