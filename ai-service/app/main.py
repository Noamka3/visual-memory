from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI

from app.api import health
from app.core.config import Settings
from app.db.engine import create_db_engine
from app.db.health import DatabaseHealthCheck


def create_app(settings: Settings | None = None) -> FastAPI:
    """Application factory: builds a fresh app so tests can inject their own settings.

    Run with: uvicorn app.main:create_app --factory
    Importing this module never reads the environment; settings are resolved only here.
    """
    resolved_settings = settings or Settings()

    @asynccontextmanager
    async def lifespan(application: FastAPI) -> AsyncIterator[None]:
        # Creating the engine opens no connection: the app starts even if the database is down.
        engine = create_db_engine(resolved_settings)
        application.state.database_health_check = DatabaseHealthCheck(
            engine, resolved_settings.db_readiness_statement_timeout_ms
        )
        try:
            yield
        finally:
            engine.dispose()

    application = FastAPI(title="Visual Memory AI Service", version="0.1.0", lifespan=lifespan)
    application.state.settings = resolved_settings
    application.include_router(health.router)
    return application
