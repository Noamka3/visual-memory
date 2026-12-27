import os
import signal
import subprocess
import sys
from pathlib import Path

import pytest

from app.jobs.single_worker_lock import AnotherWorkerIsRunningError, SingleWorkerLock

HOLD_THE_LOCK_UNTIL_KILLED = """
import subprocess, sys, time
from pathlib import Path
from app.jobs.single_worker_lock import SingleWorkerLock
lock = SingleWorkerLock(Path(sys.argv[1]))
lock.acquire()
# Like a worker that is running ffmpeg when it is killed.
child = subprocess.Popen(["sleep", "60"])
print(child.pid, flush=True)
time.sleep(60)
"""


@pytest.fixture
def lock_file(tmp_path: Path) -> Path:
    return tmp_path / "worker.lock"


def test_a_second_worker_is_refused_until_the_first_one_ends(lock_file: Path) -> None:
    first, second = SingleWorkerLock(lock_file), SingleWorkerLock(lock_file)
    first.acquire()

    with pytest.raises(AnotherWorkerIsRunningError):
        second.acquire()

    first.release()
    second.acquire()
    second.release()


def test_a_killed_process_does_not_keep_the_lock(lock_file: Path) -> None:
    """The operating system releases it, even while a program that the process had started still runs."""
    command = [sys.executable, "-c", HOLD_THE_LOCK_UNTIL_KILLED, str(lock_file)]
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as other_process:
        child_pid = int(other_process.stdout.readline())
        try:
            lock = SingleWorkerLock(lock_file)
            with pytest.raises(AnotherWorkerIsRunningError):
                lock.acquire()

            other_process.kill()
            other_process.wait()
            lock.acquire()
            lock.release()
        finally:
            os.kill(child_pid, signal.SIGKILL)
