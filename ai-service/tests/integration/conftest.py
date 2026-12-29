"""Isolated PostgreSQL for integration tests.

Every run starts a throwaway pgvector container on a dynamic port, with random credentials
that exist only for the run. The development database and its .env are never used.
The container is initialized exactly like the development one: the init scripts
(pgvector) and the role/schema bootstrap from infra/postgres.
"""

import secrets
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path
from shutil import rmtree
from tempfile import mkdtemp

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import URL, Connection, Engine, create_engine, delete
from sqlalchemy.orm import Session, sessionmaker
from testcontainers.community.postgres import PostgresContainer

from app.core.config import Settings
from app.db.engine import create_application_engine, create_db_engine
from app.db.migrations import MIGRATION_SEARCH_PATH
from app.db.models import ActiveIndexRow, AnalysisRunRow, IndexJobRow, JobIndexRow, SearchIndexRow

POSTGRES_IMAGE = "pgvector/pgvector:0.8.2-pg17"
DATABASE_NAME = "visual_memory"
DEVELOPMENT_PORT = 5434
SERVICE_ROOT = Path(__file__).resolve().parents[2]
INFRA_POSTGRES = Path(__file__).resolve().parents[3] / "infra" / "postgres"
BOOTSTRAP_SCRIPT = "/bootstrap/01-roles-and-schemas.sql"


@dataclass(frozen=True)
class IsolatedDatabase:
    host: str
    port: int
    admin_user: str
    admin_password: str = field(repr=False)
    ai_password: str = field(repr=False)
    backend_password: str = field(repr=False)
    container: PostgresContainer = field(repr=False, compare=False)
    lock_dir: Path

    def ai_settings(self, **overrides: object) -> Settings:
        values: dict[str, object] = {
            "app_env": "test",
            "db_host": self.host,
            "db_port": self.port,
            "db_name": DATABASE_NAME,
            "ai_db_password": self.ai_password,
            "worker_enabled": False,  # a test that needs the worker asks for it
            "worker_lock_dir": self.lock_dir,
            "evidence_dir": self.lock_dir / "evidence",  # never the development directory
            "evidence_min_free_disk_bytes": 0,
        }
        values.update(overrides)
        return Settings(**values)

    def admin_url(self) -> URL:
        return URL.create(
            "postgresql+psycopg",
            username=self.admin_user,
            password=self.admin_password,
            host=self.host,
            port=self.port,
            database=DATABASE_NAME,
        )


def random_password() -> str:
    return secrets.token_urlsafe(32)


def run_bootstrap(container: PostgresContainer, admin_user: str) -> None:
    result = container.exec(
        [
            "psql",
            "-X",
            "-q",
            "-v",
            "ON_ERROR_STOP=1",
            "--single-transaction",
            "-U",
            admin_user,
            "-d",
            DATABASE_NAME,
            "-f",
            BOOTSTRAP_SCRIPT,
        ]
    )
    if result.exit_code != 0:
        # psql output may echo configuration; report only the exit code.
        raise RuntimeError(f"Database bootstrap failed with exit code {result.exit_code}")


def start(container: PostgresContainer) -> None:
    """Starts the container; a failure is reported in fixed words.

    While it waits for the database, testcontainers runs psql with the administrator password on the
    command line, and its error for a database that did not become ready quotes that command. The
    failure is handled after the `except` block: an exception raised inside the block, by `stop()` for
    instance, would carry that error along as its context, and pytest prints the context too.
    """
    failed = False
    try:
        container.start()
    except Exception:  # noqa: BLE001 - whatever failed, its text must not be printed
        failed = True
    if failed:
        container.stop()
        raise RuntimeError("The test database container could not be started.")


@contextmanager
def started_database() -> Iterator[IsolatedDatabase]:
    """A new throwaway database, initialized like the development one; removed when the block ends."""
    admin_user = "test_admin"
    admin_password = random_password()
    ai_password = random_password()
    backend_password = random_password()
    container = (
        PostgresContainer(
            POSTGRES_IMAGE,
            username=admin_user,
            password=admin_password,
            dbname=DATABASE_NAME,
            driver=None,
        )
        .with_env("BACKEND_DB_PASSWORD", backend_password)
        .with_env("AI_DB_PASSWORD", ai_password)
        .with_volume_mapping(str(INFRA_POSTGRES / "init"), "/docker-entrypoint-initdb.d", "ro")
        .with_volume_mapping(str(INFRA_POSTGRES / "bootstrap"), "/bootstrap", "ro")
    )
    start(container)
    lock_dir = mkdtemp(prefix="visual-memory-test-locks-")
    try:
        run_bootstrap(container, admin_user)
        yield IsolatedDatabase(
            host=container.get_container_host_ip(),
            port=int(container.get_exposed_port(5432)),
            admin_user=admin_user,
            admin_password=admin_password,
            ai_password=ai_password,
            backend_password=backend_password,
            container=container,
            lock_dir=Path(lock_dir),
        )
    finally:
        container.stop()
        rmtree(lock_dir)


@pytest.fixture(scope="session")
def isolated_database() -> Iterator[IsolatedDatabase]:
    with started_database() as database:
        yield database


@pytest.fixture(scope="session")
def admin_engine(isolated_database: IsolatedDatabase) -> Iterator[Engine]:
    """Superuser connection, used only to arrange test fixtures (e.g. tables in core/public)."""
    engine = create_engine(isolated_database.admin_url())
    yield engine
    engine.dispose()


def alembic_config(connection: Connection) -> Config:
    """Alembic's configuration, using the given connection instead of the environment's settings."""
    config = Config(str(SERVICE_ROOT / "alembic.ini"))
    config.attributes["connection"] = connection
    config.attributes["configure_logger"] = False
    return config


@pytest.fixture(scope="session")
def migration_engine(isolated_database: IsolatedDatabase) -> Iterator[Engine]:
    """Connects as ai_app, the way the migrations do."""
    engine = create_db_engine(isolated_database.ai_settings(), search_path=MIGRATION_SEARCH_PATH)
    yield engine
    engine.dispose()


@pytest.fixture(scope="session")
def migrated_database(isolated_database: IsolatedDatabase, migration_engine: Engine) -> IsolatedDatabase:
    """The isolated database with every migration applied."""
    with migration_engine.begin() as connection:
        command.upgrade(alembic_config(connection), "head")
    return isolated_database


@pytest.fixture
def sessions(migrated_database: IsolatedDatabase) -> Iterator[sessionmaker[Session]]:
    """Opens sessions whose changes are really saved; jobs, analyses and indexes are removed after each test."""
    engine = create_application_engine(migrated_database.ai_settings())
    session_factory = sessionmaker(engine)
    yield session_factory
    with session_factory.begin() as session:
        # In this order, because nothing that is still used can be deleted.
        for table in (ActiveIndexRow, JobIndexRow, SearchIndexRow, IndexJobRow, AnalysisRunRow):
            session.execute(delete(table))
    engine.dispose()
