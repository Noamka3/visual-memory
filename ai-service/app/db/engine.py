from typing import Any

from sqlalchemy import URL, Engine, create_engine

from app.core.config import Settings
from app.db.base import DB_SCHEMA

DRIVER = "postgresql+psycopg"
APPLICATION_SEARCH_PATH = f"{DB_SCHEMA},public"  # public: pgvector's types live there


def build_database_url(settings: Settings) -> URL:
    """Builds the URL with proper escaping. str(URL) masks the password."""
    return URL.create(
        DRIVER,
        username=settings.ai_db_user,
        password=settings.ai_db_password.get_secret_value(),
        host=settings.db_host,
        port=settings.db_port,
        database=settings.db_name,
    )


def session_options(settings: Settings, *, search_path: str, statement_timeout_ms: int | None = None) -> dict[str, Any]:
    """Connection settings shared by every connection of this service (passed to psycopg)."""
    options = f"-c search_path={search_path}"
    if statement_timeout_ms is not None:
        options += f" -c statement_timeout={statement_timeout_ms}"
    return {
        "connect_timeout": settings.db_connect_timeout_seconds,
        "application_name": settings.service_name,
        "options": options,
    }


def readiness_connection_parameters(settings: Settings) -> dict[str, Any]:
    """Keyword arguments for psycopg.connect() for one readiness probe connection."""
    return {
        "host": settings.db_host,
        "port": settings.db_port,
        "dbname": settings.db_name,
        "user": settings.ai_db_user,
        "password": settings.ai_db_password.get_secret_value(),
        "autocommit": True,
        **session_options(
            settings,
            search_path=APPLICATION_SEARCH_PATH,
            statement_timeout_ms=settings.db_readiness_statement_timeout_ms,
        ),
    }


def create_application_engine(settings: Settings) -> Engine:
    """The engine of the running service: like every pooled engine, but its queries are limited in time."""
    return create_db_engine(settings, statement_timeout_ms=settings.db_statement_timeout_ms)


def create_db_engine(
    settings: Settings, *, search_path: str = APPLICATION_SEARCH_PATH, statement_timeout_ms: int | None = None
) -> Engine:
    """Creates a synchronous pooled engine. No connection is opened until first use."""
    return create_engine(
        build_database_url(settings),
        pool_pre_ping=True,
        pool_size=settings.db_pool_size,
        max_overflow=settings.db_pool_max_overflow,
        pool_timeout=settings.db_pool_timeout_seconds,
        hide_parameters=True,  # keeps the values of a failed query out of the error's text, and so out of logs
        connect_args=session_options(settings, search_path=search_path, statement_timeout_ms=statement_timeout_ms),
    )
