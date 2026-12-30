import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.middleware.trustedhost import TrustedHostMiddleware
from sqlalchemy.orm import Session, sessionmaker

from app.api import health, index_jobs
from app.api.problems import install_error_handlers
from app.core.config import Settings
from app.db.engine import create_application_engine
from app.db.health import create_database_health_check
from app.indexing.analysis_results import EVIDENCE_KINDS
from app.indexing.analysis_step import AnalysisStep
from app.indexing.database_analysis_results import DatabaseAnalysisResults
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.evidence_step import EvidenceLimits, EvidenceStep
from app.indexing.external_program import find_required_program
from app.indexing.frame_extractor import FrameExtractor
from app.indexing.frame_selection import SelectionRule
from app.indexing.index_step import IndexStep
from app.indexing.pipeline import IndexingPipeline
from app.indexing.search_index import SegmentSettings
from app.indexing.text_vector_step import TextVectorStep
from app.indexing.thumbnail_maker import ThumbnailMaker
from app.indexing.video_files import VideoFiles
from app.indexing.video_probe import VideoProbe
from app.jobs.index_job import AttemptLimits
from app.jobs.intake import IndexJobIntake
from app.jobs.job_reader import IndexJobReader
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
    # If a log line cannot be written, Python would print the failure on stderr, together with the text of
    # the error that was to be logged without it.
    logging.raiseExceptions = False
    resolved_settings = settings or Settings()
    engine = create_application_engine(resolved_settings)
    sessions = sessionmaker(engine)
    worker = _create_worker(resolved_settings, sessions) if resolved_settings.worker_enabled else None
    single_worker_lock = create_single_worker_lock(resolved_settings)

    @asynccontextmanager
    async def run_worker_while_the_service_runs(_: FastAPI) -> AsyncIterator[None]:
        if worker is not None:
            single_worker_lock.acquire()
            worker.start()
        yield
        if worker is not None:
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
    application.state.worker = worker
    application.state.index_job_intake = IndexJobIntake(sessions)
    application.state.index_job_reader = IndexJobReader(sessions)
    # Runs before the routes. Without the redirect, a foreign name is only refused.
    application.add_middleware(
        TrustedHostMiddleware, allowed_hosts=resolved_settings.ai_service_allowed_hosts, www_redirect=False
    )
    install_error_handlers(application)
    application.include_router(health.router)
    application.include_router(index_jobs.router)
    return application


def _create_worker(settings: Settings, sessions: sessionmaker[Session]) -> IndexJobWorker:
    """Fails if ffprobe or ffmpeg is not installed: without them, no video could be processed."""
    probe = VideoProbe(
        find_required_program(settings.ffprobe_program),
        settings.ffprobe_timeout_seconds,
        settings.ffprobe_scan_max_seconds,
    )
    ffmpeg = find_required_program(settings.ffmpeg_program)
    thumbnail_maker = ThumbnailMaker(ffmpeg, settings.ffmpeg_timeout_seconds, settings.thumbnail_max_seconds)
    evidence_step = EvidenceStep(
        sessions,
        EvidenceFiles(settings.evidence_dir),
        FrameExtractor(ffmpeg, settings.evidence_look_ms, settings.evidence_max_side),
        probe,
        SelectionRule(still_ms=settings.evidence_still_ms, moving_ms=settings.evidence_moving_ms),
        EvidenceLimits(min_free_disk_bytes=settings.evidence_min_free_disk_bytes),
        settings.evidence_part_timeout_seconds,
    )
    results = DatabaseAnalysisResults(sessions)
    segment_settings = SegmentSettings(settings.segment_length_ms, settings.segment_overlap_ms)
    return IndexJobWorker(
        sessions,
        IndexingPipeline(
            sessions,
            VideoFiles(settings.video_storage_dir),
            probe,
            thumbnail_maker,
            evidence_step,
            # The models come in Phase 3. Until then every analysis is noted as not available.
            AnalysisStep(EVIDENCE_KINDS, stages=[], results=results),
            TextVectorStep(sessions, results, segment_settings, encoder=None),
            IndexStep(sessions, segment_settings),
        ),
        AttemptLimits(settings.worker_max_attempts, settings.worker_max_total_attempts),
        settings.worker_idle_seconds,
        settings.worker_retry_delay_seconds,
    )
