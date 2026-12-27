from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI
from sqlalchemy.orm import sessionmaker

from app.api import health, index_jobs
from app.api.problems import install_error_handlers
from app.core.config import Settings
from app.db.engine import create_application_engine
from app.db.health import create_database_health_check
from app.indexing.pipeline import IndexingPipeline
from app.jobs.intake import IndexJobIntake
from app.jobs.single_worker_lock import create_single_worker_lock
from app.jobs.worker import IndexJobWorker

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
    sessions = sessionmaker(engine)
    worker = IndexJobWorker(
        sessions, IndexingPipeline(), resolved_settings.worker_max_attempts, resolved_settings.worker_idle_seconds
    )
    single_worker_lock = create_single_worker_lock(resolved_settings)

    @asynccontextmanager
    async def run_worker_while_the_service_runs(_: FastAPI) -> AsyncIterator[None]:
        if resolved_settings.worker_enabled:
            single_worker_lock.acquire()
            worker.start()
        yield
        if resolved_settings.worker_enabled:
            has_stopped = worker.stop()
            # While the last job still runs, the lock is kept until the process ends.
            if has_stopped:
                single_worker_lock.release()
        engine.dispose()

    application = FastAPI(
        title="Visual Memory AI Service",
        version="0.1.0",
        lifespan=run_worker_while_the_service_runs,
        max_body_size=MAX_REQUEST_BODY_BYTES,
    )
    application.state.settings = resolved_settings
    application.state.database_health_check = create_database_health_check(resolved_settings)
    # Kept with the application, because the lock ends with this object.
    application.state.single_worker_lock = single_worker_lock
    application.state.index_job_intake = IndexJobIntake(sessions)
    install_error_handlers(application)
    application.include_router(health.router)
    application.include_router(index_jobs.router)
    return application
