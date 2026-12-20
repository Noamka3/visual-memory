import logging
import socket
import threading
import time
from collections.abc import Iterator

import pytest
from pydantic import SecretStr

from app.core.config import Settings
from app.db.engine import (
    APPLICATION_SEARCH_PATH,
    build_database_url,
    create_db_engine,
    readiness_connection_parameters,
)
from app.db.health import create_database_health_check
from tests.conftest import UNIT_TEST_PASSWORD

UPPER_BOUND_SECONDS = 1.0


@pytest.fixture
def silent_server_port() -> Iterator[int]:
    """Accepts TCP connections and never answers, like a database that hangs during connect."""
    server = socket.create_server(("127.0.0.1", 0))
    accepted: list[socket.socket] = []
    stop = threading.Event()

    def accept_forever() -> None:
        server.settimeout(0.1)
        while not stop.is_set():
            try:
                accepted.append(server.accept()[0])
            except TimeoutError:
                continue

    thread = threading.Thread(target=accept_forever, daemon=True)
    thread.start()
    yield server.getsockname()[1]
    stop.set()
    thread.join()
    for connection in accepted:
        connection.close()
    server.close()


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


def test_readiness_connections_carry_the_statement_timeout_and_search_path(settings: Settings) -> None:
    parameters = readiness_connection_parameters(settings)

    assert parameters["connect_timeout"] == settings.db_connect_timeout_seconds
    assert parameters["autocommit"] is True
    assert parameters["options"] == (
        f"-c search_path={APPLICATION_SEARCH_PATH} -c statement_timeout={settings.db_readiness_statement_timeout_ms}"
    )


def test_creating_the_health_check_does_not_connect(settings: Settings) -> None:
    create_database_health_check(settings)  # nothing listens on settings.db_port: must not raise


def test_readiness_fails_fast_when_the_connection_is_refused(
    settings: Settings, caplog: pytest.LogCaptureFixture
) -> None:
    check = create_database_health_check(settings)

    started = time.monotonic()
    with caplog.at_level(logging.WARNING):
        ready = check.is_ready()

    assert ready is False
    assert time.monotonic() - started < UPPER_BOUND_SECONDS
    assert "OperationalError" in caplog.text
    assert UNIT_TEST_PASSWORD not in caplog.text


def test_readiness_is_bounded_by_the_connect_timeout(settings: Settings, silent_server_port: int) -> None:
    check = create_database_health_check(settings.model_copy(update={"db_port": silent_server_port}))

    started = time.monotonic()
    ready = check.is_ready()
    elapsed = time.monotonic() - started

    assert ready is False
    connect_timeout = settings.db_connect_timeout_seconds
    assert connect_timeout - 0.1 <= elapsed < settings.db_readiness_timeout_seconds + 0.5


def test_readiness_fails_fast_when_the_concurrency_limit_is_reached(
    settings: Settings, silent_server_port: int, caplog: pytest.LogCaptureFixture
) -> None:
    check = create_database_health_check(settings.model_copy(update={"db_port": silent_server_port}))
    busy = [threading.Thread(target=check.is_ready) for _ in range(settings.db_readiness_max_concurrency)]
    for thread in busy:
        thread.start()
    time.sleep(0.2)  # both probes are now waiting in connect

    started = time.monotonic()
    with caplog.at_level(logging.WARNING):
        ready = check.is_ready()
    elapsed = time.monotonic() - started
    for thread in busy:
        thread.join()

    assert ready is False
    assert elapsed < 0.1
    assert "concurrency limit reached" in caplog.text
