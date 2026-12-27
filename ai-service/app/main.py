from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI
from sqlalchemy.orm import sessionmaker

from app.api import health, index_jobs
from app.api.problems import install_error_handlers
from app.core.config import Settings
from app.db.engine import create_application_engine
from app.db.health import create_database_health_check
from app.jobs.intake import IndexJobIntake

# The largest request is a job of about 200 bytes.
MAX_REQUEST_BODY_BYTES = 16 * 1024


def create_app(settings: Settings | None = None) -> FastAPI:
    """Application factory: builds a fresh app so tests can inject their own settings.

    Run with: uvicorn app.main:create_app --factory
    Importing this module never reads the environment; settings are resolved only here.
    Nothing here connects to the database: the app starts even if the database is down.
    """
    resolved_settings = settings or Settings()
    engine = create_application_engine(resolved_settings)

    @asynccontextmanager
    async def close_database_connections_at_shutdown(_: FastAPI) -> AsyncIterator[None]:
        yield
        engine.dispose()

    application = FastAPI(
        title="Visual Memory AI Service",
        version="0.1.0",
        lifespan=close_database_connections_at_shutdown,
        max_body_size=MAX_REQUEST_BODY_BYTES,
    )
    application.state.settings = resolved_settings
    application.state.database_health_check = create_database_health_check(resolved_settings)
    application.state.index_job_intake = IndexJobIntake(sessionmaker(engine))
    install_error_handlers(application)
    application.include_router(health.router)
    application.include_router(index_jobs.router)
    return application
