"""Makes sure that only one worker runs on this computer (docs/ARCHITECTURE.md, Section 5.5).

Recovery relies on it: a job that is marked as running when the worker starts can only be left over
from a process that ended. With a second worker it could be a job in progress.

This is not a distributed lock: it does not see a worker on another computer or in another container.
"""

import fcntl
import hashlib
import socket
from pathlib import Path
from typing import TextIO

from app.core.config import Settings


class AnotherWorkerIsRunningError(Exception):
    def __init__(self) -> None:
        super().__init__("Another ai-service already runs a worker for this database. Only one is allowed.")


class SingleWorkerLock:
    """A lock on a file. The operating system releases it when the process ends, even after a crash."""

    def __init__(self, path: Path) -> None:
        self._path = path
        self._file: TextIO | None = None

    @property
    def owner(self) -> str:
        """The same for every service that needs this lock, and for no other. Without the path itself."""
        return hashlib.sha256(f"{socket.gethostname()}:{self._path.absolute()}".encode()).hexdigest()[:16]

    def acquire(self) -> None:
        self._path.parent.mkdir(parents=True, exist_ok=True)
        file = self._path.open("a")
        try:
            fcntl.flock(file, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            file.close()
            raise AnotherWorkerIsRunningError from None
        self._file = file

    def release(self) -> None:
        """The empty file stays: deleting it could take the lock away from a worker that just started."""
        if self._file is not None:
            self._file.close()
            self._file = None


def create_single_worker_lock(settings: Settings) -> SingleWorkerLock:
    """One lock for each database, so that tests can run next to a development service."""
    file_name = f"visual-memory-worker-{settings.db_port}-{settings.db_name}.lock"
    return SingleWorkerLock(settings.worker_lock_dir / file_name)
