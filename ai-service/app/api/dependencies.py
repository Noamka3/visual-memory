from fastapi import Request

from app.core.config import Settings
from app.db.health import DatabaseHealthCheck
from app.jobs.intake import IndexJobIntake


def get_settings(request: Request) -> Settings:
    return request.app.state.settings


def get_database_health_check(request: Request) -> DatabaseHealthCheck:
    return request.app.state.database_health_check


def get_index_job_intake(request: Request) -> IndexJobIntake:
    return request.app.state.index_job_intake
