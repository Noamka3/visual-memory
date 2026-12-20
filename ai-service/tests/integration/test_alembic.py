"""Alembic manages only the retrieval schema.

Covers the behavior with no migrations (no dummy revisions exist) and verifies that
autogenerate matches the explicitly qualified retrieval schema and never produces
operations for core or public.
"""

from collections.abc import Iterator
from pathlib import Path
from typing import Any

import pytest
from alembic import command
from alembic.autogenerate import compare_metadata
from alembic.config import Config
from alembic.migration import MigrationContext
from alembic.script import ScriptDirectory
from sqlalchemy import Column, Connection, Engine, Integer, MetaData, Table, text

from app.db.base import DB_SCHEMA
from app.db.engine import APPLICATION_SEARCH_PATH, create_db_engine
from app.db.migrations import MIGRATION_SEARCH_PATH, migration_context_options
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.integration

SERVICE_ROOT = Path(__file__).resolve().parents[2]
PROBE_TABLE = "autogen_probe"


@pytest.fixture(scope="module")
def migration_engine(isolated_database: IsolatedDatabase) -> Iterator[Engine]:
    engine = create_db_engine(isolated_database.ai_settings(), search_path=MIGRATION_SEARCH_PATH)
    yield engine
    engine.dispose()


@pytest.fixture(scope="module")
def foreign_tables(admin_engine: Engine) -> Iterator[None]:
    """Tables owned by others in core and public, which autogenerate must never touch."""
    with admin_engine.begin() as connection:
        connection.execute(text("CREATE TABLE core.foreign_probe (id int)"))
        connection.execute(text("CREATE TABLE public.foreign_probe (id int)"))
    yield
    with admin_engine.begin() as connection:
        connection.execute(text("DROP TABLE core.foreign_probe, public.foreign_probe"))


def alembic_config(connection: Connection) -> Config:
    config = Config(str(SERVICE_ROOT / "alembic.ini"))
    config.attributes["connection"] = connection
    config.attributes["configure_logger"] = False
    return config


def probe_metadata() -> MetaData:
    metadata = MetaData(schema=DB_SCHEMA)
    Table(PROBE_TABLE, metadata, Column("id", Integer, primary_key=True))
    return metadata


def autogenerate_diff(connection: Connection, metadata: MetaData) -> list[Any]:
    options = {**migration_context_options(), "target_metadata": metadata}
    return compare_metadata(MigrationContext.configure(connection, opts=options), metadata)


def table_names_in_diff(diff: list[Any]) -> list[tuple[str, str | None, str]]:
    return [(operation, table.schema, table.name) for operation, table in diff]


def test_there_are_no_migration_revisions_yet() -> None:
    script = ScriptDirectory.from_config(Config(str(SERVICE_ROOT / "alembic.ini")))

    assert list(script.walk_revisions()) == []
    assert script.get_heads() == []


def test_upgrade_with_no_migrations_succeeds_and_stays_inside_retrieval(
    migration_engine: Engine, admin_engine: Engine
) -> None:
    with migration_engine.begin() as connection:
        command.upgrade(alembic_config(connection), "head")

    with migration_engine.connect() as connection:
        current = MigrationContext.configure(
            connection, opts={"version_table_schema": DB_SCHEMA}
        ).get_current_revision()
    with admin_engine.connect() as connection:
        version_tables = connection.execute(
            text("SELECT schemaname, tableowner FROM pg_tables WHERE tablename = 'alembic_version'")
        ).all()

    assert current is None
    # Alembic creates its version table even when there is nothing to apply: in retrieval,
    # owned by ai_app, never in core or public.
    assert version_tables == [(DB_SCHEMA, "ai_app")]


def test_check_reports_no_pending_changes(migration_engine: Engine, foreign_tables: None) -> None:
    with migration_engine.connect() as connection:
        command.check(alembic_config(connection))


def test_autogenerate_ignores_core_and_public(migration_engine: Engine, foreign_tables: None) -> None:
    with migration_engine.connect() as connection:
        diff = autogenerate_diff(connection, MetaData(schema=DB_SCHEMA))

    assert diff == []


def test_autogenerate_adds_a_missing_retrieval_table_with_its_schema(migration_engine: Engine) -> None:
    with migration_engine.connect() as connection:
        diff = autogenerate_diff(connection, probe_metadata())

    assert table_names_in_diff(diff) == [("add_table", DB_SCHEMA, PROBE_TABLE)]


def test_autogenerate_matches_an_existing_retrieval_table(migration_engine: Engine, foreign_tables: None) -> None:
    with migration_engine.connect() as connection:
        transaction = connection.begin()
        connection.execute(text(f"CREATE TABLE {DB_SCHEMA}.{PROBE_TABLE} (id int PRIMARY KEY)"))
        diff = autogenerate_diff(connection, probe_metadata())
        transaction.rollback()

    assert diff == []


def test_application_search_path_would_hide_retrieval_from_autogenerate(isolated_database: IsolatedDatabase) -> None:
    """Why migrations use search_path=public.

    With retrieval as the connection's default schema, PostgreSQL reflection reports its
    tables with schema None; they no longer match MetaData(schema="retrieval") and an
    existing table is reported as missing.
    """
    engine = create_db_engine(isolated_database.ai_settings(), search_path=APPLICATION_SEARCH_PATH)
    try:
        with engine.connect() as connection:
            transaction = connection.begin()
            connection.execute(text(f"CREATE TABLE {DB_SCHEMA}.{PROBE_TABLE} (id int PRIMARY KEY)"))
            diff = autogenerate_diff(connection, probe_metadata())
            transaction.rollback()
    finally:
        engine.dispose()

    assert ("add_table", DB_SCHEMA, PROBE_TABLE) in table_names_in_diff(diff)
