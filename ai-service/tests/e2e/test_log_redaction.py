"""Unit test (no Docker, not marked e2e): E2E logs are redacted before they can be kept or uploaded."""

import sys
from pathlib import Path

from tests.e2e.conftest import REDACTED, running

FIRST_SECRET = "first-fake-secret-for-redaction-test"
SECOND_SECRET = "second-fake-secret-for-redaction-test"


def test_process_log_is_redacted_when_the_process_stops(tmp_path: Path) -> None:
    log_path = tmp_path / "service.log"
    script = f"print('connecting with {FIRST_SECRET} and {SECOND_SECRET}', flush=True)"

    with running(
        [sys.executable, "-c", script], cwd=tmp_path, env={}, log_path=log_path,
        secrets=(FIRST_SECRET, SECOND_SECRET),
    ) as process:
        process.wait(timeout=10)

    log = log_path.read_text(encoding="utf-8")
    assert log.strip() == f"connecting with {REDACTED} and {REDACTED}"
