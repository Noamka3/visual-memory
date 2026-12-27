from pydantic import SecretStr

from app.core.config import Settings
from app.db.engine import (
    APPLICATION_SEARCH_PATH,
    build_database_url,
    create_db_engine,
    readiness_connection_parameters,
)
from tests.conftest import UNIT_TEST_PASSWORD


def test_database_url_uses_psycopg_and_settings(settings: Settings) -> None:
    url = build_database_url(settings)

    assert url.drivername == "postgresql+psycopg"
    assert (url.host, url.port, url.database, url.username) == (
        settings.db_host,
        settings.db_port,
        settings.db_name,
        "ai_app",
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


def test_engine_has_a_bounded_pool_and_the_application_search_path_is_retrieval_first(settings: Settings) -> None:
    # That connections really use this search path is checked against a real database in
    # tests/integration/test_database_permissions.py.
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
