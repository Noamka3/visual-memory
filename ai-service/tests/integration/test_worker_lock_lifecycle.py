"""The single-worker lock of the real service, from its start to its end."""

import os
import signal
import subprocess
import sys
import time
import urllib.request
from collections.abc import Iterator
from contextlib import contextmanager
from threading import Event

import pytest
from fastapi.testclient import TestClient
from sqlalchemy.orm import Session, sessionmaker

from app.indexing.pipeline import IndexingPipeline
from app.jobs.index_job import IndexJob
from app.jobs.single_worker_lock import AnotherWorkerIsRunningError, create_single_worker_lock
from app.jobs.worker import IndexJobWorker
from app.main import create_app
from tests.conftest import THIS_COMPUTER, unused_local_port
from tests.integration.conftest import DATABASE_NAME, SERVICE_ROOT, IsolatedDatabase
from tests.integration.worker_helpers import TEST_LIMIT_SECONDS, add_job, wait_until

pytestmark = pytest.mark.integration

START_LIMIT_SECONDS = 20


def lock_is_free(database: IsolatedDatabase) -> bool:
    lock = create_single_worker_lock(database.ai_settings())
    try:
        lock.acquire()
    except AnotherWorkerIsRunningError:
        return False
    lock.release()
    return True


def start_service(database: IsolatedDatabase, port: int) -> subprocess.Popen:
    environment = {
        "PATH": os.environ["PATH"],
        # Where the program of Docker finds its settings.
        "HOME": os.environ["HOME"],
        "DB_HOST": database.host,
        "DB_PORT": str(database.port),
        "DB_NAME": DATABASE_NAME,
        "AI_DB_PASSWORD": database.ai_password,
        "WORKER_LOCK_DIR": str(database.lock_dir),
        "EVIDENCE_DIR": str(database.lock_dir / "evidence"),
    }
    command = [sys.executable, "-m", "uvicorn", "app.main:create_app", "--factory", "--port", str(port)]
    return subprocess.Popen(
        command, cwd=SERVICE_ROOT, env=environment, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
    )


@contextmanager
def running_service(database: IsolatedDatabase) -> Iterator[subprocess.Popen]:
    port = unused_local_port()
    process = start_service(database, port)
    try:
        wait_for_health(process, port)
        yield process
    finally:
        process.kill()
        process.wait()


def wait_for_health(process: subprocess.Popen, port: int) -> None:
    deadline = time.monotonic() + START_LIMIT_SECONDS
    while time.monotonic() < deadline:
        assert process.poll() is None, "the service ended while it was starting"
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=1):
                return
        except OSError:
            time.sleep(0.05)
    pytest.fail("the service did not start in time")


@pytest.mark.parametrize("end", [signal.SIGTERM, signal.SIGKILL], ids=["normal stop", "killed"])
def test_the_service_holds_the_lock_until_it_ends(migrated_database: IsolatedDatabase, end: signal.Signals) -> None:
    with running_service(migrated_database) as service:
        assert not lock_is_free(migrated_database)

        service.send_signal(end)
        service.wait(START_LIMIT_SECONDS)

        assert lock_is_free(migrated_database)


def test_a_second_service_ends_at_once_and_the_first_keeps_the_lock(migrated_database: IsolatedDatabase) -> None:
    with running_service(migrated_database) as first:
        second = start_service(migrated_database, unused_local_port())

        assert second.wait(START_LIMIT_SECONDS) != 0
        assert first.poll() is None
        assert not lock_is_free(migrated_database)


def test_the_lock_is_kept_while_a_job_outlives_the_shutdown(
    migrated_database: IsolatedDatabase, sessions: sessionmaker[Session], monkeypatch: pytest.MonkeyPatch
) -> None:
    """The process normally ends right after. Until then no other worker may recover the job."""
    has_started, may_finish = Event(), Event()
    workers = []

    def take_long(_: IndexingPipeline, job: IndexJob, __: Event) -> IndexJob:
        has_started.set()
        may_finish.wait(TEST_LIMIT_SECONDS)
        return job

    original_stop = IndexJobWorker.stop

    def stop_impatiently(worker: IndexJobWorker) -> bool:
        workers.append(worker)
        return original_stop(worker, timeout_seconds=0.05)

    monkeypatch.setattr(IndexingPipeline, "process", take_long)
    monkeypatch.setattr(IndexJobWorker, "stop", stop_impatiently)
    add_job(sessions)
    application = create_app(migrated_database.ai_settings(worker_enabled=True))
    try:
        with TestClient(application, base_url=THIS_COMPUTER):
            assert has_started.wait(TEST_LIMIT_SECONDS)

        assert not lock_is_free(migrated_database)
    finally:
        may_finish.set()
        wait_until(lambda: original_stop(workers[0]))
        application.state.single_worker_lock.release()
