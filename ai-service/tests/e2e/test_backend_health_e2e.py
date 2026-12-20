"""End-to-end: the backend jar's health groups against a real ai-service and an isolated database.

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

from pathlib import Path

import pytest

from tests.conftest import leaked_secrets
from tests.e2e.conftest import RunningService, ai_service, http_get, secrets_of
from tests.integration.conftest import IsolatedDatabase
from tests.integration.stalling_proxy import stalling_proxy

pytestmark = pytest.mark.e2e

AI_READINESS_BUDGET_SECONDS = 3.0  # ai-service default DB_READINESS_TIMEOUT_SECONDS
MARGIN_SECONDS = 0.5
CLIENT_LOGGER = "HttpAiServiceClient"


def client_warnings(backend: RunningService, after_offset: int) -> list[str]:
    return [line for line in backend.log()[after_offset:].splitlines() if CLIENT_LOGGER in line]


def assert_no_secrets(database: IsolatedDatabase, *services: RunningService) -> None:
    for service in services:
        assert leaked_secrets(service.log(), secrets_of(database)) == [], service.log_path.name


def test_healthy_stack_is_up(
    backend: RunningService, isolated_database: IsolatedDatabase, ai_service_port: int, tmp_path: Path
) -> None:
    with ai_service(
        ai_service_port, isolated_database.host, isolated_database.port, isolated_database, tmp_path / "ai-service.log"
    ) as ai:
        ai_group = http_get(f"{backend.base_url}/actuator/health/ai-service")
        readiness = http_get(f"{backend.base_url}/actuator/health/readiness")
        root = http_get(f"{backend.base_url}/actuator/health")

    assert (ai_group.status, ai_group.body) == (200, {"status": "UP", "components": {"aiService": {"status": "UP"}}})
    assert readiness.status == 200
    assert root.status == 200
    assert_no_secrets(isolated_database, backend, ai)


def test_hanging_database_is_reported_as_not_ready_within_budget(
    backend: RunningService, isolated_database: IsolatedDatabase, ai_service_port: int, tmp_path: Path
) -> None:
    log_offset = len(backend.log())
    with (
        stalling_proxy(isolated_database.host, isolated_database.port) as proxy,
        ai_service(
            ai_service_port, "127.0.0.1", proxy.port, isolated_database, tmp_path / "ai-service.log"
        ) as ai,
    ):
        python_ready = http_get(f"{ai.base_url}/health/ready")
        ai_group = http_get(f"{backend.base_url}/actuator/health/ai-service")
        liveness = http_get(f"{backend.base_url}/actuator/health/liveness")
        clients_released = proxy.all_clients_closed(1.0)

    budget = AI_READINESS_BUDGET_SECONDS + MARGIN_SECONDS
    assert (python_ready.status, python_ready.body) == (503, {"status": "DOWN", "checks": {"database": "DOWN"}})
    assert python_ready.elapsed < budget
    assert (ai_group.status, ai_group.body) == (503, {"status": "DOWN", "components": {"aiService": {"status": "DOWN"}}})
    assert ai_group.elapsed < budget
    assert liveness.status == 200 and liveness.elapsed < MARGIN_SECONDS
    assert clients_released
    assert client_warnings(backend, log_offset) == []  # a valid "not ready" answer, not a transport failure
    assert_no_secrets(isolated_database, backend, ai)


def test_stopped_ai_service_is_down_without_affecting_backend_probes(
    backend: RunningService, isolated_database: IsolatedDatabase
) -> None:
    log_offset = len(backend.log())

    ai_group = http_get(f"{backend.base_url}/actuator/health/ai-service")
    liveness = http_get(f"{backend.base_url}/actuator/health/liveness")
    readiness = http_get(f"{backend.base_url}/actuator/health/readiness")

    assert ai_group.status == 503
    assert liveness.status == 200
    assert readiness.status == 200
    warnings = client_warnings(backend, log_offset)
    assert len(warnings) == 1 and "ConnectException" in warnings[0]
    assert_no_secrets(isolated_database, backend)
