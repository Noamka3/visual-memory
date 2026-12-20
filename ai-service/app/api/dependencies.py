from fastapi import Request

from app.core.config import Settings
from app.db.health import DatabaseHealthCheck


def get_settings(request: Request) -> Settings:
    return request.app.state.settings


def get_database_health_check(request: Request) -> DatabaseHealthCheck:
    return request.app.state.database_health_check
