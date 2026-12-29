"""The application role (ai_app) is confined to the retrieval schema and can use pgvector."""

from collections.abc import Iterator

import pytest
from pgvector.sqlalchemy import Vector
from sqlalchemy import Connection, Engine, cast, literal, select, text
from sqlalchemy.exc import DBAPIError

from app.db.engine import APPLICATION_SEARCH_PATH, create_db_engine
from tests.conftest import leaked_secrets
from tests.integration.conftest import (
    DATABASE_NAME,
    DEVELOPMENT_PORT,
    IsolatedDatabase,
    run_bootstrap,
    started_database,
)

pytestmark = pytest.mark.integration

INSUFFICIENT_PRIVILEGE = "42501"
VERIFY_SCRIPT = "/bootstrap/verify-roles-and-schemas.sql"


@pytest.fixture(scope="module")
def ai_engine(isolated_database: IsolatedDatabase) -> Iterator[Engine]:
    engine = create_db_engine(isolated_database.ai_settings())
    yield engine
    engine.dispose()


@pytest.fixture
def ai_connection(ai_engine: Engine) -> Iterator[Connection]:
    """Every test runs in a transaction that is rolled back: nothing persists."""
    with ai_engine.connect() as connection:
        transaction = connection.begin()
        yield connection
        transaction.rollback()


def sqlstate_of(connection: Connection, statement: str) -> str | None:
    """Runs a statement inside a savepoint and returns the SQLSTATE it failed with."""
    savepoint = connection.begin_nested()
    try:
        connection.execute(text(statement))
    except DBAPIError as error:
        savepoint.rollback()
        return getattr(error.orig, "sqlstate", None)
    savepoint.rollback()
    return None


def test_tests_use_an_isolated_database_not_the_development_one(isolated_database: IsolatedDatabase) -> None:
    assert isolated_database.port != DEVELOPMENT_PORT


def test_connects_as_ai_app_with_retrieval_as_default_schema(ai_connection: Connection) -> None:
    user, schema, search_path = ai_connection.execute(
        text("SELECT current_user, current_schema(), current_setting('search_path')")
    ).one()

    assert (user, schema) == ("ai_app", "retrieval")
    assert search_path == APPLICATION_SEARCH_PATH


def test_ai_app_owns_the_retrieval_schema(ai_connection: Connection) -> None:
    owner = ai_connection.execute(
        text("SELECT pg_get_userbyid(nspowner) FROM pg_namespace WHERE nspname = 'retrieval'")
    ).scalar_one()

    assert owner == "ai_app"


def test_ai_app_has_no_elevated_attributes(ai_connection: Connection) -> None:
    attributes = ai_connection.execute(
        text(
            "SELECT rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls "
            "FROM pg_roles WHERE rolname = current_user"
        )
    ).one()

    assert not any(attributes)


def test_ai_app_cannot_access_the_core_schema(ai_connection: Connection) -> None:
    usage, create = ai_connection.execute(
        text("SELECT has_schema_privilege('core', 'USAGE'), has_schema_privilege('core', 'CREATE')")
    ).one()

    assert (usage, create) == (False, False)
    assert sqlstate_of(ai_connection, "CREATE TABLE core.intrusion (id int)") == INSUFFICIENT_PRIVILEGE


def test_ai_app_cannot_create_objects_in_public(ai_connection: Connection) -> None:
    assert sqlstate_of(ai_connection, "CREATE TABLE public.intrusion (id int)") == INSUFFICIENT_PRIVILEGE


def test_ai_app_cannot_create_temporary_tables(ai_connection: Connection) -> None:
    assert sqlstate_of(ai_connection, "CREATE TEMP TABLE scratch (id int)") == INSUFFICIENT_PRIVILEGE


def test_ai_app_can_create_vector_tables_in_retrieval(ai_connection: Connection) -> None:
    assert sqlstate_of(ai_connection, "CREATE TABLE retrieval.probe (embedding vector(3))") is None


def test_vector_type_and_operators_are_usable_from_sql(ai_connection: Connection) -> None:
    distance = ai_connection.execute(text("SELECT '[1,2,3]'::vector <-> '[1,2,4]'::vector")).scalar_one()

    assert distance == pytest.approx(1.0)


def test_vector_type_round_trips_through_sqlalchemy(ai_connection: Connection) -> None:
    embedding = cast(literal([1.0, 2.0, 3.0], type_=Vector(3)), Vector(3))

    value, distance = ai_connection.execute(select(embedding, embedding.l2_distance([1.0, 2.0, 4.0]))).one()

    assert list(value) == [1.0, 2.0, 3.0]
    assert distance == pytest.approx(1.0)


def psql(database: IsolatedDatabase, *arguments: str) -> str:
    """Runs psql inside the database's container as the administrator and returns what it printed."""
    exit_code, output = database.container.exec(
        [
            "psql",
            "-X",
            "-q",
            "-t",
            "-A",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            database.admin_user,
            "-d",
            DATABASE_NAME,
            *arguments,
        ]
    )
    assert exit_code == 0
    return output.decode()


def failed_verification_checks(database: IsolatedDatabase) -> set[str]:
    """The checks of infra's read-only verification script that do not pass."""
    # Unaligned, rows only: one "check name|t" line per check, with f when the check fails.
    checks = [line.rsplit("|", 1) for line in psql(database, "-f", VERIFY_SCRIPT).splitlines() if "|" in line]
    assert checks, "the verification script printed no checks"
    return {name for name, passed in checks if passed != "t"}


def test_running_the_bootstrap_again_restores_what_it_enforces() -> None:
    """Loosened roles and privileges are noticed by the verification script and undone by a second run."""
    with started_database() as database:
        psql(database, "-c", "ALTER ROLE ai_app CREATEDB")
        psql(database, "-c", f"GRANT CONNECT ON DATABASE {DATABASE_NAME} TO PUBLIC")
        psql(database, "-c", "GRANT CREATE ON SCHEMA public TO PUBLIC")
        psql(database, "-c", f"ALTER DATABASE {DATABASE_NAME} SET log_error_verbosity = 'verbose'")
        failed_when_loosened = failed_verification_checks(database)

        run_bootstrap(database.container, database.admin_user)
        failed_after_the_second_run = failed_verification_checks(database)

    assert failed_when_loosened == {
        "roles have no elevated attributes",
        "PUBLIC cannot connect",
        "backend_app cannot create in public",
        "ai_app cannot create in public",
        "errors are logged without the refused row",
    }
    assert failed_after_the_second_run == set()


@pytest.mark.parametrize("setting", ["log_statement = 'all'", "log_min_duration_statement = 0"])
def test_the_bootstrap_does_not_log_the_passwords_if_statements_are_logged(setting: str) -> None:
    with started_database() as database:
        psql(database, "-c", f"ALTER ROLE {database.admin_user} SET {setting}")
        run_bootstrap(database.container, database.admin_user)
        log = b"".join(database.container.get_logs()).decode()

    assert "SET log_min_error_statement" in log, "the setting works"
    assert leaked_secrets(log, (database.ai_password, database.backend_password)) == []


def test_a_bootstrap_that_fails_does_not_log_the_passwords() -> None:
    """PostgreSQL logs a statement that failed, and the passwords are part of two statements."""
    with started_database() as database:
        psql(database, "-c", f"ALTER DATABASE {DATABASE_NAME} SET default_transaction_read_only = on")
        with pytest.raises(RuntimeError, match="exit code"):
            run_bootstrap(database.container, database.admin_user)
        log = b"".join(database.container.get_logs()).decode()

    assert "cannot execute ALTER ROLE in a read-only transaction" in log
    assert leaked_secrets(log, (database.ai_password, database.backend_password)) == []
