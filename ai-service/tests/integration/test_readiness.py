"""Readiness against a real database: success, bounded failures, and no leaked credentials."""

import logging
import time

import pytest
from fastapi.testclient import TestClient

from app.db.engine import create_db_engine
from app.db.health import DatabaseHealthCheck
from app.main import create_app
from tests.integration.conftest import IsolatedDatabase, random_password

pytestmark = pytest.mark.integration

STATEMENT_TIMEOUT_SQLSTATE = "57014"
TIME_BOUND_SECONDS = 3


def timed_readiness(check: DatabaseHealthCheck) -> tuple[bool, float]:
    started = time.monotonic()
    ready = check.is_ready()
    return ready, time.monotonic() - started


def test_readiness_endpoint_is_up_with_a_reachable_database(isolated_database: IsolatedDatabase) -> None:
    with TestClient(create_app(isolated_database.ai_settings())) as client:
        response = client.get("/health/ready")

    assert response.status_code == 200
    assert response.json() == {"status": "UP", "checks": {"database": "UP"}}


def test_readiness_is_bounded_by_the_statement_timeout(
    isolated_database: IsolatedDatabase, caplog: pytest.LogCaptureFixture
) -> None:
    engine = create_db_engine(isolated_database.ai_settings())
    check = DatabaseHealthCheck(engine, statement_timeout_ms=200, probe_sql="SELECT pg_sleep(5)")
    try:
        with caplog.at_level(logging.WARNING):
            ready, elapsed = timed_readiness(check)
    finally:
        engine.dispose()

    assert ready is False
    assert elapsed < TIME_BOUND_SECONDS
    assert STATEMENT_TIMEOUT_SQLSTATE in caplog.text


def test_statement_timeout_does_not_leak_into_pooled_connections(isolated_database: IsolatedDatabase) -> None:
    engine = create_db_engine(isolated_database.ai_settings(db_pool_size=1, db_pool_max_overflow=0))
    try:
        assert DatabaseHealthCheck(engine, statement_timeout_ms=200).is_ready()
        with engine.connect() as connection:
            timeout = connection.exec_driver_sql("SHOW statement_timeout").scalar_one()
    finally:
        engine.dispose()

    assert timeout == "0"


def test_readiness_is_bounded_by_the_pool_acquisition_timeout(
    isolated_database: IsolatedDatabase, caplog: pytest.LogCaptureFixture
) -> None:
    settings = isolated_database.ai_settings(db_pool_size=1, db_pool_max_overflow=0, db_pool_timeout_seconds=0.5)
    engine = create_db_engine(settings)
    check = DatabaseHealthCheck(engine, settings.db_readiness_statement_timeout_ms)
    try:
        with engine.connect(), caplog.at_level(logging.WARNING):  # holds the only pooled connection
            ready, elapsed = timed_readiness(check)
    finally:
        engine.dispose()

    assert ready is False
    assert elapsed < TIME_BOUND_SECONDS
    assert "TimeoutError" in caplog.text


def test_authentication_failure_is_reported_without_credentials(
    isolated_database: IsolatedDatabase, caplog: pytest.LogCaptureFixture
) -> None:
    wrong_password = random_password()
    settings = isolated_database.ai_settings(ai_db_password=wrong_password)

    with caplog.at_level(logging.DEBUG), TestClient(create_app(settings)) as client:
        response = client.get("/health/ready")

    assert response.status_code == 503
    assert response.json() == {"status": "DOWN", "checks": {"database": "DOWN"}}
    assert "OperationalError" in caplog.text
    for secret in (wrong_password, isolated_database.ai_password, isolated_database.admin_password):
        assert secret not in caplog.text
        assert secret not in response.text
