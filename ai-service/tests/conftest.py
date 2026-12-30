import socket
from collections.abc import Iterator
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.core.config import Settings
from app.indexing.evidence_files import EvidenceFiles
from app.main import create_app

# Variables that could point tests at the development database or leak its credentials.
DEVELOPMENT_ENVIRONMENT_VARIABLES = (
    "APP_ENV",
    "SERVICE_NAME",
    "DB_HOST",
    "DB_PORT",
    "DB_NAME",
    "AI_DB_USER",
    "AI_DB_PASSWORD",
    "BACKEND_DB_PASSWORD",
    "POSTGRES_USER",
    "POSTGRES_PASSWORD",
    "POSTGRES_DB",
    "AI_SERVICE_ALLOWED_HOSTS",
)

# The service answers only requests for its own names, so a test client has to use one of them.
THIS_COMPUTER = "http://127.0.0.1"
UNIT_TEST_PASSWORD = "unit-test-placeholder-not-a-real-secret"


@pytest.fixture(autouse=True, scope="session")
def isolate_from_development_environment() -> Iterator[None]:
    """Tests never read development configuration or credentials from the environment."""
    patch = pytest.MonkeyPatch()
    for name in DEVELOPMENT_ENVIRONMENT_VARIABLES:
        patch.delenv(name, raising=False)
    yield
    patch.undo()


REPOSITORY_DATA_DIR = Path(__file__).resolve().parents[2] / "data"


def content_of(directory: Path) -> dict[Path, tuple[int, int]]:
    """Every file with its size and the time of its last change."""
    files = [path for path in directory.rglob("*") if path.is_file()]
    return {file: (file.stat().st_size, file.stat().st_mtime_ns) for file in files}


@pytest.fixture(autouse=True, scope="session")
def keep_away_from_development_data() -> Iterator[None]:
    """No test may write to the repository's data directory, which holds the developer's own data.

    A test that points EvidenceFiles there fails at once. The comparison at the end also covers
    services that run as a process of their own.
    """
    original = EvidenceFiles.__init__

    def refuse_development_data(files: EvidenceFiles, root: Path) -> None:
        if root.resolve().is_relative_to(REPOSITORY_DATA_DIR):
            pytest.fail("A test tried to use the development data directory for evidence.")
        original(files, root)

    before = content_of(REPOSITORY_DATA_DIR)
    patch = pytest.MonkeyPatch()
    patch.setattr(EvidenceFiles, "__init__", refuse_development_data)
    yield
    patch.undo()
    assert content_of(REPOSITORY_DATA_DIR) == before, "a test changed the development data directory"


def leaked_secrets(text: str, secrets: tuple[str, ...]) -> list[int]:
    """Positions of the secrets that occur in text.

    Assert on this (``== []``) instead of ``secret not in text``: a failing assertion then reports
    only positions, so the secret itself never reaches test output or CI reports.
    """
    return [position for position, secret in enumerate(secrets) if secret in text]


def leaked_pieces(text: str, secret: str, length: int = 4) -> list[int]:
    """Start positions of the parts of the secret, `length` characters long, that occur in text.

    Finds a secret that was printed only in part, which leaked_secrets cannot. Assert on it the
    same way (``== []``).
    """
    return [start for start in range(len(secret) - length + 1) if secret[start : start + length] in text]


def unused_local_port() -> int:
    """A local port with nothing listening on it (connections are refused immediately)."""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


@pytest.fixture
def settings() -> Settings:
    """Unit-test settings: a database address where nothing listens."""
    return Settings(
        app_env="test",
        db_host="127.0.0.1",
        db_port=unused_local_port(),
        ai_db_password=UNIT_TEST_PASSWORD,
        worker_enabled=False,
    )


@pytest.fixture
def client(settings: Settings) -> Iterator[TestClient]:
    with TestClient(create_app(settings), base_url=THIS_COMPUTER) as test_client:
        yield test_client
