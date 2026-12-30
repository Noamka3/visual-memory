"""Readiness against a real, isolated database: success, bounded failures, and no leaked credentials."""

import logging
import threading
import time
from collections.abc import Iterator
from threading import Event

import pytest
from fastapi.testclient import TestClient

from app.core.config import Settings
from app.db.health import DatabaseHealthCheck, create_database_health_check
from app.jobs.worker import IndexJobWorker
from app.main import create_app
from tests.conftest import THIS_COMPUTER, leaked_secrets
from tests.integration.conftest import IsolatedDatabase, random_password
from tests.integration.stalling_proxy import StallingProxy, stalling_proxy
from tests.integration.worker_helpers import SHORT_WAIT, wait_until

pytestmark = pytest.mark.integration

STATEMENT_TIMEOUT_SQLSTATE = "57014"
READINESS_TIMEOUT_SECONDS = 2.5  # above the 2s minimum connect timeout, keeps the suite fast
MARGIN_SECONDS = 0.5
CLIENT_CLOSE_WAIT_SECONDS = 1.0


@pytest.fixture
def settings(isolated_database: IsolatedDatabase) -> Settings:
    return isolated_database.ai_settings(db_readiness_timeout_seconds=READINESS_TIMEOUT_SECONDS)


@pytest.fixture
def stalled_proxy(isolated_database: IsolatedDatabase) -> Iterator[StallingProxy]:
    with stalling_proxy(isolated_database.host, isolated_database.port) as proxy:
        yield proxy


def through(proxy: StallingProxy, settings: Settings) -> Settings:
    return settings.model_copy(update={"db_host": "127.0.0.1", "db_port": proxy.port})


def timed_readiness(check: DatabaseHealthCheck) -> tuple[bool, float]:
    started = time.monotonic()
    ready = check.is_ready()
    return ready, time.monotonic() - started


def test_readiness_endpoint_is_up_with_a_reachable_database(settings: Settings) -> None:
    with TestClient(create_app(settings), base_url=THIS_COMPUTER) as client:
        response = client.get("/health/ready")

    assert response.status_code == 200
    assert response.json() == {"status": "UP", "checks": {"database": "UP"}}


def test_readiness_says_whether_the_worker_is_alive(
    migrated_database: IsolatedDatabase, monkeypatch: pytest.MonkeyPatch
) -> None:
    """A stopped worker leaves every job waiting, although the service still accepts new ones."""
    defects = Event()

    def fail_when_asked(_: IndexJobWorker) -> bool:
        if defects.is_set():
            raise ValueError("made up")
        return False

    monkeypatch.setattr(IndexJobWorker, "run_once", fail_when_asked)
    settings = migrated_database.ai_settings(worker_enabled=True, worker_idle_seconds=SHORT_WAIT)
    with TestClient(create_app(settings), base_url=THIS_COMPUTER) as client:
        while_it_works = client.get("/health/ready")
        defects.set()
        wait_until(lambda: client.get("/health/ready").status_code == 503)
        afterwards = client.get("/health/ready")
        liveness = client.get("/health")

    assert (while_it_works.status_code, while_it_works.json()) == (
        200,
        {"status": "UP", "checks": {"database": "UP", "worker": "UP"}},
    )
    assert afterwards.json() == {"status": "DOWN", "checks": {"database": "UP", "worker": "DOWN"}}
    assert liveness.status_code == 200


def test_readiness_endpoint_stays_up_for_more_requests_than_the_concurrency_limit(settings: Settings) -> None:
    requests = settings.db_readiness_max_concurrency + 1

    with TestClient(create_app(settings), base_url=THIS_COMPUTER) as client:
        status_codes = [client.get("/health/ready").status_code for _ in range(requests)]

    assert status_codes == [200] * requests


def test_readiness_is_up_through_a_healthy_proxy(isolated_database: IsolatedDatabase, settings: Settings) -> None:
    with stalling_proxy(isolated_database.host, isolated_database.port, stall_queries=False) as proxy:
        assert create_database_health_check(through(proxy, settings)).is_ready() is True


def test_slow_statements_are_stopped_by_the_server(settings: Settings, caplog: pytest.LogCaptureFixture) -> None:
    check = create_database_health_check(settings, probe_sql="SELECT pg_sleep(5)")

    with caplog.at_level(logging.WARNING):
        ready, elapsed = timed_readiness(check)

    assert ready is False
    assert elapsed < settings.db_readiness_statement_timeout_ms / 1000 + MARGIN_SECONDS
    assert STATEMENT_TIMEOUT_SQLSTATE in caplog.text


def test_half_open_connection_is_aborted_at_the_deadline(
    stalled_proxy: StallingProxy, settings: Settings, caplog: pytest.LogCaptureFixture
) -> None:
    check = create_database_health_check(through(stalled_proxy, settings))

    with caplog.at_level(logging.WARNING):
        ready, elapsed = timed_readiness(check)

    assert ready is False
    assert elapsed < READINESS_TIMEOUT_SECONDS + MARGIN_SECONDS
    assert "deadline exceeded" in caplog.text
    assert not any(isinstance(thread, threading.Timer) for thread in threading.enumerate())  # deadline timer gone
    assert stalled_proxy.all_clients_closed(CLIENT_CLOSE_WAIT_SECONDS)  # the client socket was released


def test_concurrent_probes_beyond_the_limit_fail_fast(
    stalled_proxy: StallingProxy, settings: Settings, caplog: pytest.LogCaptureFixture
) -> None:
    check = create_database_health_check(through(stalled_proxy, settings))
    busy = [threading.Thread(target=check.is_ready) for _ in range(settings.db_readiness_max_concurrency)]
    for thread in busy:
        thread.start()
    time.sleep(0.5)  # both probes are connected and stalled

    with caplog.at_level(logging.WARNING):
        ready, elapsed = timed_readiness(check)
    for thread in busy:
        thread.join()

    assert ready is False
    assert elapsed < 0.1
    assert "concurrency limit reached" in caplog.text
    assert stalled_proxy.connection_count == settings.db_readiness_max_concurrency
    assert stalled_proxy.all_clients_closed(CLIENT_CLOSE_WAIT_SECONDS)


def test_readiness_endpoint_reports_down_within_budget_when_the_database_hangs(
    stalled_proxy: StallingProxy, settings: Settings
) -> None:
    with TestClient(create_app(through(stalled_proxy, settings)), base_url=THIS_COMPUTER) as client:
        started = time.monotonic()
        response = client.get("/health/ready")
        elapsed = time.monotonic() - started

    assert response.status_code == 503
    assert response.json() == {"status": "DOWN", "checks": {"database": "DOWN"}}
    assert elapsed < READINESS_TIMEOUT_SECONDS + MARGIN_SECONDS


def test_authentication_failure_is_reported_without_credentials(
    isolated_database: IsolatedDatabase, caplog: pytest.LogCaptureFixture
) -> None:
    wrong_password = random_password()
    wrong = isolated_database.ai_settings(ai_db_password=wrong_password)  # validated: stays a SecretStr

    with caplog.at_level(logging.DEBUG), TestClient(create_app(wrong), base_url=THIS_COMPUTER) as client:
        response = client.get("/health/ready")

    assert response.status_code == 503
    # Searched first: the checks below print the text they compare when they fail.
    secrets = (wrong_password, isolated_database.ai_password, isolated_database.admin_password)
    assert leaked_secrets(caplog.text, secrets) == []
    assert leaked_secrets(response.text, secrets) == []
    assert response.json() == {"status": "DOWN", "checks": {"database": "DOWN"}}
    assert "OperationalError" in caplog.text
    # Other libraries log at DEBUG too; only the application's own warning is compared. psycopg gives
    # no SQLSTATE for a failed connection attempt, a rejected password included.
    readiness_warnings = [record.getMessage() for record in caplog.records if record.name == "app.db.health"]
    assert readiness_warnings == ["Database readiness check failed: OperationalError (sqlstate=None)"]
