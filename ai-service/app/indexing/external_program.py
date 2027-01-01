"""Runs programs such as ffprobe, which read files that nobody has checked.

The program is started without a shell, gets no secrets of this service, and has a time limit. When
the limit passes, the service stops, or the output is refused, the program is ended together with
everything it has started.
"""

import contextlib
import logging
import os
import select
import shutil
import signal
import subprocess
import time
from collections.abc import Callable
from pathlib import Path
from threading import Event
from typing import IO

from app.jobs.errors import ProcessingStoppedError

logger = logging.getLogger(__name__)

READ_SIZE = 64 * 1024
# How long a shutdown or a passed time limit can stay unnoticed.
CHECK_INTERVAL_SECONDS = 0.2
# A killed program is gone at once, unless it is waiting for a disk that does not answer.
MAX_SECONDS_TO_END = 5


class RequiredProgramMissingError(Exception):
    def __init__(self, name: str) -> None:
        super().__init__(f"The program {name} is required and was not found.")


class ProgramNotStartedError(OSError):
    pass


class ProgramTimeoutError(Exception):
    pass


class OutputTooLargeError(Exception):
    pass


class LimitedOutput:
    """Collects the output of a program, and refuses it as soon as it is too large."""

    def __init__(self, max_bytes: int) -> None:
        self._max_bytes = max_bytes
        self._content = bytearray()

    def add(self, piece: bytes) -> None:
        if len(self._content) + len(piece) > self._max_bytes:
            raise OutputTooLargeError
        self._content.extend(piece)

    @property
    def content(self) -> bytes:
        return bytes(self._content)


def find_required_program(name: str) -> str:
    path = shutil.which(name)
    if path is None:
        raise RequiredProgramMissingError(name)
    return os.path.abspath(path)


def no_check() -> None:
    pass


def run_program(
    command: list[str],
    timeout_seconds: float,
    handle_output: Callable[[bytes], None],
    stop_requested: Event,
    check_resources: Callable[[], None] = no_check,
    handle_errors: Callable[[bytes], None] | None = None,
    environment: dict[str, str] | None = None,
    working_directory: Path | None = None,
) -> int:
    """Runs the command and returns its exit code, which is negative if a signal ended it.

    The output is handed over in pieces of at most READ_SIZE bytes and never collected here. An
    exception from handle_output ends the program too. Raises ProgramNotStartedError if it cannot start.
    check_resources is called about five times a second, and ends the program with an exception.
    handle_errors gets the error texts in the same way. They can quote the video, so they must neither be
    kept nor logged. Without it, the system throws them away. The call lasts until every pipe is closed, also by
    programs that the command has started itself.
    """
    deadline = time.monotonic() + timeout_seconds
    try:
        process = subprocess.Popen(
            command,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            # Thrown away by the system, error texts can neither fill the memory, nor block the program, nor
            # reach a log.
            stderr=subprocess.DEVNULL if handle_errors is None else subprocess.PIPE,
            # Without this, the program would inherit the database password.
            env={"LC_ALL": "C"} | (environment or {}),
            cwd=working_directory,
            # A group of its own, so that everything the program starts can be ended with it.
            start_new_session=True,
        )
    except OSError as error:
        raise ProgramNotStartedError from error

    def check() -> None:
        if stop_requested.is_set():
            raise ProcessingStoppedError
        if time.monotonic() >= deadline:
            raise ProgramTimeoutError
        check_resources()

    try:
        handlers = {process.stdout: handle_output}
        if handle_errors is not None:
            handlers[process.stderr] = handle_errors
        _read_to_the_end(handlers, check)
        return _wait_for_exit(process, check)
    finally:
        _end(process)


def _read_to_the_end(handlers: dict[IO[bytes], Callable[[bytes], None]], check: Callable[[], None]) -> None:
    """Reads from whichever pipe has something. Waiting for one of them would let the other one fill up."""
    open_pipes = list(handlers)
    while open_pipes:
        check()
        # Waits only briefly, so the limits also hold while the program prints nothing.
        pipes_with_output, _, _ = select.select(open_pipes, [], [], CHECK_INTERVAL_SECONDS)
        for pipe in pipes_with_output:
            piece = os.read(pipe.fileno(), READ_SIZE)
            if piece:
                handlers[pipe](piece)
            else:
                open_pipes.remove(pipe)


def _wait_for_exit(process: subprocess.Popen, check: Callable[[], None]) -> int:
    while True:
        check()
        try:
            return process.wait(CHECK_INTERVAL_SECONDS)
        except subprocess.TimeoutExpired:
            continue


def _end(process: subprocess.Popen) -> None:
    has_ended_by_itself = process.returncode is not None
    if not has_ended_by_itself:
        # It can have ended a moment ago. macOS then refuses the signal, and that error must not hide
        # the reason why the program was to be ended.
        with contextlib.suppress(ProcessLookupError, PermissionError):
            os.killpg(process.pid, signal.SIGKILL)
        try:
            process.wait(MAX_SECONDS_TO_END)
        except subprocess.TimeoutExpired:
            # The system ends it when the disk answers. Waiting longer would block all other videos.
            logger.warning("An external program could not be ended yet")
    process.stdout.close()
    if process.stderr is not None:
        process.stderr.close()
