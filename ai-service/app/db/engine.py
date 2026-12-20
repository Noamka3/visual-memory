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


def create_db_engine(settings: Settings, *, search_path: str = APPLICATION_SEARCH_PATH) -> Engine:
    """Creates a synchronous engine. No connection is opened until first use."""
    return create_engine(
        build_database_url(settings),
        pool_pre_ping=True,
        pool_size=settings.db_pool_size,
        max_overflow=settings.db_pool_max_overflow,
        pool_timeout=settings.db_pool_timeout_seconds,
        connect_args={
            "connect_timeout": settings.db_connect_timeout_seconds,
            "application_name": settings.service_name,
            "options": f"-c search_path={search_path}",
        },
    )
