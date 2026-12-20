from fastapi import FastAPI

from app.api import health
from app.core.config import Settings


def create_app(settings: Settings | None = None) -> FastAPI:
    """Application factory: builds a fresh app so tests can inject their own settings."""
    resolved_settings = settings or Settings()
    application = FastAPI(title="Visual Memory AI Service", version="0.1.0")
    application.state.settings = resolved_settings
    application.include_router(health.router)
    return application


app = create_app()
