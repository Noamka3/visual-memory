from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Response, status
from pydantic import BaseModel

from app.api.dependencies import get_database_health_check, get_settings
from app.core.config import Settings
from app.db.health import DatabaseHealthCheck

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
) -> ReadinessResponse:
    """Readiness: dependencies are reachable. Returns 503 without error details when not ready."""
    database_status: CheckStatus = "UP" if database.is_ready() else "DOWN"
    if database_status == "DOWN":
        response.status_code = status.HTTP_503_SERVICE_UNAVAILABLE
    return ReadinessResponse(status=database_status, checks={"database": database_status})
