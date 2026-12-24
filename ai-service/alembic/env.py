"""Alembic environment: migrations for the retrieval schema only.

The connection URL is never stored in alembic.ini. It is built from environment variables
(app.core.config.Settings), or a connection is passed in by tests via
config.attributes["connection"].

Tests also set config.attributes["configure_logger"] to False. Otherwise fileConfig would disable
the loggers that already exist, and later tests in the same run would capture nothing from them.
"""

from logging.config import fileConfig

from alembic import context
from sqlalchemy.engine import Connection

from app.core.config import Settings
from app.db.engine import create_db_engine
from app.db.migrations import MIGRATION_SEARCH_PATH, migration_context_options

config = context.config

if config.config_file_name is not None and config.attributes.get("configure_logger", True):
    fileConfig(config.config_file_name)


def run_migrations(connection: Connection) -> None:
    context.configure(connection=connection, **migration_context_options())
    with context.begin_transaction():
        context.run_migrations()


def run_migrations_online() -> None:
    provided_connection = config.attributes.get("connection")
    if provided_connection is not None:
        run_migrations(provided_connection)
        return

    engine = create_db_engine(Settings(), search_path=MIGRATION_SEARCH_PATH)
    try:
        with engine.connect() as connection:
            run_migrations(connection)
    finally:
        engine.dispose()


if context.is_offline_mode():
    raise RuntimeError("Offline (--sql) migrations are not supported; run against a database.")

run_migrations_online()
