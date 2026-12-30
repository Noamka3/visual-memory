"""End-to-end: the packaged backend is reached only from its own computer, unless it is opened on purpose.

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import socket
from collections.abc import Callable
from contextlib import AbstractContextManager
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import pytest

from tests.conftest import unused_local_port
from tests.e2e.conftest import RunningService, backend_jar, http_get, log_events
from tests.integration.conftest import IsolatedDatabase

pytestmark = pytest.mark.e2e

WARNING = "The backend can be reached from the network, and it has no login"

StartBackend = Callable[[dict[str, str]], AbstractContextManager[RunningService]]


@pytest.fixture
def start_backend(isolated_database: IsolatedDatabase, tmp_path: Path) -> StartBackend:
    def start(environment: dict[str, str]) -> AbstractContextManager[RunningService]:
        directory = tmp_path / uuid4().hex
        directory.mkdir()
        return backend_jar(
            isolated_database,
            unused_local_port(),
            directory / "storage",
            directory / "backend.log",
            environment=environment,
        )

    return start


@pytest.fixture
def network_address() -> str:
    """The address under which other computers reach this one."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        try:
            # Sends nothing: it only asks the system which address it would use. 192.0.2.1 is a documentation address.
            probe.connect(("192.0.2.1", 9))
        except OSError:
            pytest.skip("this computer has no network")
        return str(probe.getsockname()[0])


def is_reachable(service: RunningService, address: str) -> bool:
    port = urlsplit(service.base_url).port
    return http_get(f"http://{address}:{port}/actuator/health/liveness", timeout=5).status == 200


def warnings_of(service: RunningService) -> list[str]:
    return [event.message for event in log_events(service.log()) if event.message.startswith(WARNING)]


def test_without_a_setting_only_this_computer_reaches_the_backend(
    start_backend: StartBackend, network_address: str
) -> None:
    with start_backend({}) as backend:
        assert is_reachable(backend, "127.0.0.1")
        assert is_reachable(backend, "localhost")
        assert not is_reachable(backend, network_address)
        assert warnings_of(backend) == []


def test_the_backend_can_be_opened_on_purpose_and_warns(start_backend: StartBackend, network_address: str) -> None:
    """Also shows that the test above would notice an open backend."""
    with start_backend({"SERVER_ADDRESS": "0.0.0.0"}) as backend:
        assert is_reachable(backend, network_address)
        assert len(warnings_of(backend)) == 1


@pytest.mark.parametrize("lazy", ["false", "true"])
def test_an_empty_setting_stops_the_start_instead_of_opening_the_backend(
    start_backend: StartBackend, tmp_path: Path, lazy: str
) -> None:
    """Also if Spring creates only the parts that something asks for: nothing asks for this check."""
    environment = {"SERVER_ADDRESS": "", "SPRING_MAIN_LAZY_INITIALIZATION": lazy}
    with pytest.raises(RuntimeError, match="process exited with code 1"), start_backend(environment):
        pass

    (log,) = tmp_path.glob("*/backend.log")
    is_explained = "SERVER_ADDRESS (server.address) must not be empty" in log.read_text(encoding="utf-8")
    assert is_explained
