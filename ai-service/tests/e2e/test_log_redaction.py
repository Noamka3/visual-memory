"""Unit tests (no Docker, not marked e2e) of what happens to a process's log when the process stops.

The log is searched for the run's secrets as the process wrote it, and redacted before it can be
kept or uploaded. The first test shows that the search can fail a test.
"""

import sys
from pathlib import Path

import pytest

from tests.conftest import leaked_secrets
from tests.e2e.conftest import REDACTED, running

FIRST_SECRET = "first-fake-secret-for-redaction-test"
SECOND_SECRET = "second-fake-secret-for-redaction-test"


def test_a_secret_in_the_log_fails_the_test_and_the_log_is_redacted_all_the_same(tmp_path: Path) -> None:
    log_path = tmp_path / "service.log"
    script = f"print('connecting with {FIRST_SECRET} and {SECOND_SECRET}', flush=True)"

    with (
        pytest.raises(pytest.fail.Exception, match=r"service\.log held secrets") as failure,
        running(
            [sys.executable, "-c", script],
            cwd=tmp_path,
            env={},
            log_path=log_path,
            secrets=(FIRST_SECRET, SECOND_SECRET),
        ) as process,
    ):
        process.wait(timeout=10)

    # The failure itself must not print what it found: no traceback, and no secret in its text.
    assert not failure.value.pytrace
    assert leaked_secrets(str(failure.value), (FIRST_SECRET, SECOND_SECRET)) == []
    log = log_path.read_text(encoding="utf-8")
    assert log.strip() == f"connecting with {REDACTED} and {REDACTED}"


def test_a_log_without_secrets_passes_and_stays_as_written(tmp_path: Path) -> None:
    log_path = tmp_path / "service.log"

    with running(
        [sys.executable, "-c", "print('nothing to hide', flush=True)"],
        cwd=tmp_path,
        env={},
        log_path=log_path,
        secrets=(FIRST_SECRET, SECOND_SECRET),
    ) as process:
        process.wait(timeout=10)

    assert log_path.read_text(encoding="utf-8").strip() == "nothing to hide"
