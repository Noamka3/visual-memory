from fastapi import FastAPI

from app.api import health
from app.core.config import Settings
from app.db.health import create_database_health_check


def create_app(settings: Settings | None = None) -> FastAPI:
    """Application factory: builds a fresh app so tests can inject their own settings.

    Run with: uvicorn app.main:create_app --factory
    Importing this module never reads the environment; settings are resolved only here.
    Nothing here connects to the database: the app starts even if the database is down.
    A pooled engine for application queries is added with the first repository that needs it.
    """
    resolved_settings = settings or Settings()

    application = FastAPI(title="Visual Memory AI Service", version="0.1.0")
    application.state.settings = resolved_settings
    application.state.database_health_check = create_database_health_check(resolved_settings)
    application.include_router(health.router)
    return application
