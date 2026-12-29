from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Response, status
from pydantic import BaseModel

from app.api.dependencies import get_database_health_check, get_settings, get_worker
from app.core.config import Settings
from app.db.health import DatabaseHealthCheck
from app.jobs.worker import IndexJobWorker

router = APIRouter(tags=["health"])

CheckStatus = Literal["UP", "DOWN"]


class HealthResponse(BaseModel):
    status: Literal["UP"]
    service: str


class ReadinessResponse(BaseModel):
    status: CheckStatus
    checks: dict[str, CheckStatus]


@router.get("/health", response_model=HealthResponse)
def health(settings: Annotated[Settings, Depends(get_settings)]) -> HealthResponse:
    """Liveness: the process is running. Never touches the database."""
    return HealthResponse(status="UP", service=settings.service_name)


@router.get(
    "/health/ready",
    response_model=ReadinessResponse,
    responses={status.HTTP_503_SERVICE_UNAVAILABLE: {"model": ReadinessResponse}},
)
def readiness(
    response: Response,
    database: Annotated[DatabaseHealthCheck, Depends(get_database_health_check)],
    worker: Annotated[IndexJobWorker | None, Depends(get_worker)],
) -> ReadinessResponse:
    """Readiness: the database is reachable, and the worker, if there is one, is alive.

    Returns 503 without error details when not ready.
    """
    is_up = {"database": database.is_ready()}
    if worker is not None:
        is_up["worker"] = worker.is_alive()
    if not all(is_up.values()):
        response.status_code = status.HTTP_503_SERVICE_UNAVAILABLE
    checks = {name: _status(value) for name, value in is_up.items()}
    return ReadinessResponse(status=_status(all(is_up.values())), checks=checks)


def _status(is_up: bool) -> CheckStatus:
    return "UP" if is_up else "DOWN"
