"""Runs ffprobe and ffmpeg on a video that nobody has checked, where they can do no harm.

This is the only way to them. A caller chooses a MediaCommand and gets bytes or files back. Where the
program runs, and how it is ended, is the business of the sandbox (docs/ARCHITECTURE.md, Section 6.7).
"""

from collections.abc import Callable
from contextlib import AbstractContextManager
from dataclasses import dataclass
from enum import Enum, auto
from pathlib import Path
from threading import Event
from typing import Protocol

from app.decoding.received_files import ExpectedFiles, ReceivedFiles, UnexpectedFilesError
from app.indexing.external_program import (
    OutputTooLargeError,
    ProgramNotStartedError,
    ProgramTimeoutError,
    no_check,
    run_program,
)
from app.indexing.media_commands import MediaCommand
from app.jobs.errors import NotAvailableNowError, TemporaryProcessingError

DECODER_UNAVAILABLE = "Videos cannot be decoded at the moment."
DECODER_CRASHED = "The program that decodes the video crashed."

# The exit codes of infra/decoder/run-decoder.
_SUCCEEDED = 0
_FAILED = 64
_ENDED_BY_A_SIGNAL = 65
_NO_ROOM_FOR_THE_FILES = 67


class DecoderUnavailableError(NotAvailableNowError):
    """The decoder did not run. This says nothing about the video."""

    def __init__(self) -> None:
        super().__init__(DECODER_UNAVAILABLE)


class DecoderCrashedError(TemporaryProcessingError):
    """The decoder ran and did not behave. It can be the video, or for example too little memory."""

    def __init__(self) -> None:
        super().__init__(DECODER_CRASHED)


class RunState(Enum):
    """What the decoder is doing, for a run that did not end as it should."""

    NOT_STARTED = auto()
    RUNNING = auto()
    ENDED = auto()
    # Nobody answers. It may have begun, so the video can still be the reason.
    UNKNOWN = auto()


@dataclass(frozen=True)
class DecoderRun:
    """What to start for one run."""

    command: list[str]
    environment: dict[str, str]
    # Asked after a failure, to find out whose fault it can be.
    state: Callable[[], RunState]
    working_directory: Path | None = None


class Sandbox(Protocol):
    @property
    def identity(self) -> str:
        """Which decoder this is. With another one, the same video can give other results."""

    def path_of(self, video: Path) -> str:
        """Where the program finds the video."""

    def remove_abandoned(self) -> None:
        """What an earlier run of the service has left. Only while no other service uses the same decoder."""

    def prepare(
        self, arguments: list[str], video: Path, max_seconds: float, max_file_bytes: int
    ) -> AbstractContextManager[DecoderRun]:
        """arguments are those of run-decoder. max_file_bytes is what the program may write into files.

        At the end of the with block nothing of the run is left, also after an exception. Raises
        DecoderUnavailableError if the program cannot be run with all restrictions, or not be ended.
        """


class Decoder:
    def __init__(self, sandbox: Sandbox) -> None:
        self._sandbox = sandbox

    @property
    def identity(self) -> str:
        return self._sandbox.identity

    def run(
        self,
        command: MediaCommand,
        timeout_seconds: float,
        handle_output: Callable[[bytes], None],
        stop_requested: Event,
        handle_errors: Callable[[bytes], None] | None = None,
    ) -> bool:
        """Hands over what the program prints, piece by piece. Returns whether the program succeeded.

        Raises ProgramTimeoutError, what handle_output raises, DecoderUnavailableError and DecoderCrashedError.
        """
        return self._run("stdout", command, 0, timeout_seconds, handle_output, stop_requested, no_check, handle_errors)

    def run_to_files(
        self,
        command: MediaCommand,
        directory: Path,
        expected: ExpectedFiles,
        timeout_seconds: float,
        stop_requested: Event,
        check_resources: Callable[[], None] = no_check,
    ) -> bool:
        """Puts the files that the program writes into the directory, once it has succeeded.

        What the program printed is the file report.txt. Raises OutputTooLargeError for too many or too
        large files, and OSError if they cannot be written here.
        """
        files = ReceivedFiles(directory, expected)
        try:
            has_succeeded = self._run(
                "files", command, expected.max_bytes, timeout_seconds, files.add, stop_requested, check_resources, None
            )
            if has_succeeded:
                files.finish()
            return has_succeeded
        except UnexpectedFilesError as error:
            raise DecoderCrashedError from error
        finally:
            files.close()

    def _run(
        self,
        result: str,
        command: MediaCommand,
        max_file_bytes: int,
        timeout_seconds: float,
        handle_output: Callable[[bytes], None],
        stop_requested: Event,
        check_resources: Callable[[], None],
        handle_errors: Callable[[bytes], None] | None,
    ) -> bool:
        video = command.video
        arguments = [result, command.program, *command.arguments(self._sandbox.path_of(video))]
        with self._sandbox.prepare(arguments, video, timeout_seconds, max_file_bytes) as run:
            try:
                exit_code = run_program(
                    run.command,
                    timeout_seconds,
                    handle_output,
                    stop_requested,
                    check_resources,
                    handle_errors,
                    run.environment,
                    run.working_directory,
                )
            except ProgramNotStartedError as error:
                raise DecoderUnavailableError from error
            except ProgramTimeoutError as error:
                match run.state():
                    case RunState.RUNNING:
                        raise
                    case RunState.NOT_STARTED:
                        raise DecoderUnavailableError from error
                    case RunState.ENDED | RunState.UNKNOWN:
                        # It is not the video that took so long: Docker has not told us about the end.
                        raise DecoderCrashedError from error
            if exit_code == _ENDED_BY_A_SIGNAL:
                raise DecoderCrashedError
            if exit_code == _NO_ROOM_FOR_THE_FILES:
                raise OutputTooLargeError
            if exit_code not in (_SUCCEEDED, _FAILED):
                # Docker's own code, or one that a decoder has chosen that was taken over.
                raise DecoderUnavailableError if run.state() is RunState.NOT_STARTED else DecoderCrashedError
            return exit_code == _SUCCEEDED
