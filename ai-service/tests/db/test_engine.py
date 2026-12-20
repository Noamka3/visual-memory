import logging
import time

import pytest
from pydantic import SecretStr

from app.core.config import Settings
from app.db.engine import APPLICATION_SEARCH_PATH, build_database_url, create_db_engine
from app.db.health import DatabaseHealthCheck
from tests.conftest import UNIT_TEST_PASSWORD

# Non-routable address: connection attempts hang until the connect timeout (or fail fast).
BLACKHOLE_HOST = "10.255.255.1"


def test_database_url_uses_psycopg_and_settings(settings: Settings) -> None:
    url = build_database_url(settings)

    assert url.drivername == "postgresql+psycopg"
    assert (url.host, url.port, url.database, url.username) == (
        settings.db_host, settings.db_port, settings.db_name, "ai_app",
    )


def test_database_url_and_engine_never_print_the_password(settings: Settings) -> None:
    url = build_database_url(settings)
    engine = create_db_engine(settings)
    try:
        assert UNIT_TEST_PASSWORD not in str(url)
        assert UNIT_TEST_PASSWORD not in repr(url)
        assert UNIT_TEST_PASSWORD not in repr(engine)
    finally:
        engine.dispose()


def test_password_with_special_characters_is_escaped(settings: Settings) -> None:
    tricky = settings.model_copy(update={"ai_db_password": SecretStr("p@ss:w/rd?#%")})

    url = build_database_url(tricky)

    assert url.password == "p@ss:w/rd?#%"


def test_engine_applies_bounded_pool_and_application_search_path(settings: Settings) -> None:
    engine = create_db_engine(settings)
    try:
        assert engine.pool.timeout() == settings.db_pool_timeout_seconds
        assert engine.pool.size() == settings.db_pool_size
    finally:
        engine.dispose()
    assert APPLICATION_SEARCH_PATH == "retrieval,public"


def test_creating_the_engine_does_not_connect(settings: Settings) -> None:
    engine = create_db_engine(settings)  # nothing listens on settings.db_port

    assert engine.pool.checkedout() == 0
    engine.dispose()


def test_readiness_is_bounded_by_the_connect_timeout(settings: Settings, caplog: pytest.LogCaptureFixture) -> None:
    unreachable = settings.model_copy(update={"db_host": BLACKHOLE_HOST, "db_connect_timeout_seconds": 1})
    engine = create_db_engine(unreachable)
    check = DatabaseHealthCheck(engine, statement_timeout_ms=500)
    try:
        started = time.monotonic()
        with caplog.at_level(logging.WARNING):
            ready = check.is_ready()
        elapsed = time.monotonic() - started
    finally:
        engine.dispose()

    assert ready is False
    assert elapsed < 4
    assert "OperationalError" in caplog.text
    assert UNIT_TEST_PASSWORD not in caplog.text
