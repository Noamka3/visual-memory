"""Runs the decoder in a container of its own, a new one for every run (docs/ARCHITECTURE.md, Section 6.7).

For the local development only: whoever may start containers can do everything on this computer. That is
the service, and never the video or the decoder. A deployment needs another arrangement.

Every option for Docker is written here. None of them comes from a video, a job or a request.
"""

import json
import logging
import os
import subprocess
import time
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path

from app.decoding.decoder import DecoderCrashedError, DecoderRun, DecoderUnavailableError, RunState
from app.indexing.external_program import find_required_program
from app.jobs.errors import ProcessingStoppedError

logger = logging.getLogger(__name__)

# Has to be the one of infra/decoder/Dockerfile. An older image would not understand this service.
EXPECTED_INTERFACE = "1"
INTERFACE_LABEL = "dev.visual-memory.decoder.interface"
OWNER_LABEL = "dev.visual-memory.decoder.owner"
BUILD_THE_IMAGE = "Build it with infra/scripts/build-decoder.sh."

NOBODY = "65534:65534"
MAX_PROCESSES = 128
VIDEO_IN_THE_CONTAINER = "/in/video"
# Docker starts a container in less than a second. This is for a computer that is very busy.
DOCKER_TIMEOUT_SECONDS = 30
SECONDS_TO_DISAPPEAR = 5
# The container ends by itself so long after the time that the service allows. Only needed if the service is gone.
EXTRA_LIFE_SECONDS = 30
# A little more than may be received, for the archive around the files.
EXTRA_FILE_SPACE = 1.2
MAX_IMAGE_AGE = timedelta(days=60)
# Docker's own list allows most of these. A decoder that was taken over could use them on the program that ends the
# container: stop it, or let it wait behind a hundred others until it never runs.
FORBIDDEN_CALLS = (
    *("ptrace", "process_vm_readv", "process_vm_writev", "pidfd_getfd", "setpriority"),
    *("sched_setscheduler", "sched_setparam", "sched_setattr", "sched_setaffinity"),
)
# Docker adds these to a container if they are in its settings, and they can hold a password.
PROXY_VARIABLES = ("HTTP_PROXY", "HTTPS_PROXY", "FTP_PROXY", "NO_PROXY", "ALL_PROXY")
# What Docker's own program needs to find Docker. It gets no other variable, and so no password.
DOCKER_VARIABLES = ("HOME", "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG")


class DecoderNotReadyError(Exception):
    """The service cannot start, because videos could not be decoded safely."""


@dataclass(frozen=True)
class ContainerLimits:
    memory_bytes: int
    cpus: int


class ContainerSandbox:
    def __init__(self, docker: str, image_id: str, limits: ContainerLimits, owner: str) -> None:
        """image_id and not a name, which could mean another image tomorrow. owner marks the containers."""
        self._docker = docker
        self._image_id = image_id
        self._limits = limits
        self._owner = owner
        self._environment = {name: os.environ[name] for name in DOCKER_VARIABLES if name in os.environ}
        # Containers that could not be removed. No other one starts before they are gone, so they cannot pile up.
        self._left_behind: set[str] = set()
        self._identity = self._check_isolation()

    @property
    def identity(self) -> str:
        return self._identity

    def path_of(self, video: Path) -> str:
        return VIDEO_IN_THE_CONTAINER

    @contextmanager
    def prepare(
        self, arguments: list[str], video: Path, max_seconds: float, max_file_bytes: int
    ) -> Iterator[DecoderRun]:
        """Creating and starting are two steps. If the program that does both at once is ended in the middle,
        a container can appear later, when nobody looks for it any more.
        """
        for container in list(self._left_behind):
            self._remove(container)
            self._left_behind.remove(container)
        options = [*_mount(video), *_file_space(max_file_bytes)]
        program = ["/usr/local/bin/run-decoder", *arguments]
        try:
            container = self._create(options, max_seconds, program)
        except DecoderUnavailableError:
            self._show_docker(video.parent)
            container = self._create(options, max_seconds, program)
        try:
            yield DecoderRun(
                [self._docker, "start", "--attach", container], self._environment, lambda: self._state_of(container)
            )
        except BaseException as error:
            # Without this, it would go on without the service. A run that has ended by itself is removed by Docker.
            state = self._state_of(container)
            try:
                self._remove(container)
            except DecoderUnavailableError:
                self._left_behind.add(container)
                is_shutdown = isinstance(error, ProcessingStoppedError)
                if state is not RunState.NOT_STARTED and not is_shutdown:
                    # The attempt counts: a video could be the reason, and would be tried for ever.
                    raise DecoderCrashedError from error
                raise
            raise

    def remove_abandoned(self) -> None:
        """What a service that was killed has left. Only while no other service has the same owner."""
        found = self._ask_docker(
            "ps", "--all", "--quiet", "--no-trunc", "--filter", f"label={OWNER_LABEL}={self._owner}"
        )
        for container in found.split():
            self._remove(container)
            logger.warning("Removed a decoder that an earlier run of the service has left")

    def check_that_docker_sees(self, storage_dir: Path) -> None:
        """Docker Desktop shares only some directories with its containers."""
        try:
            self._show_docker(storage_dir)
        except DecoderUnavailableError:
            raise DecoderNotReadyError("Docker cannot reach VIDEO_STORAGE_DIR. Is this directory shared?") from None

    def _create(self, options: list[str], max_seconds: float, command: list[str]) -> str:
        memory = str(self._limits.memory_bytes)
        life_seconds = str(round(max_seconds + EXTRA_LIFE_SECONDS))
        return self._ask_docker(
            "create",
            *["--rm", "--pull", "never", "--label", f"{OWNER_LABEL}={self._owner}"],
            # No rights, and no way to get any.
            *["--user", NOBODY, "--cap-drop", "ALL", "--security-opt", "no-new-privileges"],
            # Nothing to reach, and nothing to change. Docker's own list of forbidden system calls stays on.
            *["--network", "none", "--ipc", "none", "--read-only"],
            # Not more than this of the computer. The same number twice means: no swap.
            *["--memory", memory, "--memory-swap", memory, "--cpus", str(self._limits.cpus)],
            *["--pids-limit", str(MAX_PROCESSES), "--ulimit", "nofile=256", "--ulimit", "core=0"],
            # The output goes to this service only. Otherwise Docker would also write it into a file.
            *["--log-driver", "none"],
            *[f"--env={spelling}=" for name in PROXY_VARIABLES for spelling in (name, name.lower())],
            *options,
            self._image_id,
            life_seconds,
            *["/usr/bin/enosys", *[f"--syscall={call}" for call in FORBIDDEN_CALLS], "--"],
            *command,
        ).strip()

    def _state_of(self, container: str) -> RunState:
        """Asks for a list, because then a container that is gone is an answer and not an error."""
        this_one = ("--all", "--no-trunc", "--filter", f"id={container}")
        try:
            state = self._ask_docker("ps", *this_one, "--format", "{{.State}}").strip()
        except DecoderUnavailableError:
            return RunState.UNKNOWN
        if state == "created":
            return RunState.NOT_STARTED
        if state == "running":
            return RunState.RUNNING
        # Mostly there is no state any more: Docker removes a container that has ended.
        return RunState.ENDED

    def _show_docker(self, directory: Path) -> None:
        """Docker Desktop does not find new files in a directory that replaces another one of the same name, for
        example after a backup was restored. It looks again when a container that has the directory itself runs.
        This one does nothing, and no video is opened in it.
        """
        self._run_to_the_end(_mount(directory), ["/bin/true"])

    def _run_to_the_end(self, options: list[str], program: list[str]) -> str:
        """For our own short programs. Returns what the program prints."""
        container = self._create(options, DOCKER_TIMEOUT_SECONDS, program)
        try:
            return self._ask_docker("start", "--attach", container)
        except BaseException:
            self._remove(container)
            raise

    def _remove(self, container: str) -> None:
        """Raises DecoderUnavailableError if it could still be running afterwards."""
        try:
            self._ask_docker("rm", "--force", "--volumes", container)
        except DecoderUnavailableError:
            # Docker also refuses if it is just removing the container by itself, because the program has ended.
            deadline = time.monotonic() + SECONDS_TO_DISAPPEAR
            while self._ask_docker("ps", "--all", "--quiet", "--filter", f"id={container}"):
                if time.monotonic() > deadline:
                    raise
                time.sleep(0.1)

    def _check_isolation(self) -> str:
        """Lets the container say what it may do. Docker could have ignored a limit without a word.

        Returns which decoder is in it.
        """
        report = self._run_to_the_end([], ["/usr/local/bin/check-isolation"])
        lines = [line.partition(" ") for line in report.splitlines()]
        found = {name: value.strip() for name, _, value in lines}
        version = found.pop("version", "")
        expected = self._expected_isolation()
        wrong = sorted(name for name in expected if found.get(name) != expected[name])
        if wrong or not version:
            raise DecoderNotReadyError(f"The decoder is not isolated as required: {', '.join(wrong) or 'version'}.")
        return f"ffmpeg {version}"

    def _expected_isolation(self) -> dict[str, str]:
        no_capabilities = "0" * 16
        return {
            "user": NOBODY,
            **{name: no_capabilities for name in ("CapInh", "CapPrm", "CapEff", "CapBnd", "CapAmb")},
            "NoNewPrivs": "1",
            # 2 means that a list of system calls is active.
            "Seccomp": "2",
            # Docker's own list, and FORBIDDEN_CALLS.
            "Seccomp_filters": "2",
            # Only the interface to itself.
            "network": "lo",
            "memory": str(self._limits.memory_bytes),
            "swap": "0",
            "processes": str(MAX_PROCESSES),
            # How much of 100,000 microseconds.
            "cpu": f"{self._limits.cpus * 100_000} 100000",
            "root": "read-only",
            "docker": "absent",
            "priorities": "fixed",
        }

    def _ask_docker(self, *arguments: str) -> str:
        return ask_docker(self._docker, self._environment, *arguments)


def open_container_sandbox(image: str, limits: ContainerLimits, owner: str, storage_dir: Path) -> ContainerSandbox:
    """Raises DecoderNotReadyError if anything is missing that the isolation needs. There is no other way to decode."""
    docker = find_required_program("docker")
    environment = {name: os.environ[name] for name in DOCKER_VARIABLES if name in os.environ}
    _mount(storage_dir.resolve())
    try:
        available = json.loads(ask_docker(docker, environment, "info", "--format", "{{json .}}"))
        if available.get("ServerErrors"):
            # Not every version of Docker's client fails without its server. 28.0.4 only mentions it here.
            raise DecoderUnavailableError
    except DecoderUnavailableError:
        raise DecoderNotReadyError("Docker does not answer. It is needed to decode videos safely.") from None
    if available["MemTotal"] < limits.memory_bytes:
        raise DecoderNotReadyError("Docker has less memory than DECODER_MEMORY_BYTES.")
    limits = ContainerLimits(limits.memory_bytes, min(limits.cpus, available["NCPU"]))

    try:
        [found] = json.loads(ask_docker(docker, environment, "image", "inspect", image))
    except DecoderUnavailableError:
        raise DecoderNotReadyError(f"The image of the decoder is missing. {BUILD_THE_IMAGE}") from None
    if (found["Config"].get("Labels") or {}).get(INTERFACE_LABEL) != EXPECTED_INTERFACE:
        raise DecoderNotReadyError(f"The image of the decoder belongs to another version. {BUILD_THE_IMAGE}")
    if datetime.now(UTC) - datetime.fromisoformat(found["Created"]) > MAX_IMAGE_AGE:
        logger.warning("The image of the decoder is old and may miss security fixes. %s", BUILD_THE_IMAGE)
    try:
        sandbox = ContainerSandbox(docker, found["Id"], limits, owner)
    except DecoderUnavailableError:
        raise DecoderNotReadyError("The decoder does not run with all its restrictions.") from None
    # It may also appear later: then each job waits for it.
    if storage_dir.exists():
        sandbox.check_that_docker_sees(storage_dir.resolve())
    return sandbox


def ask_docker(docker: str, environment: dict[str, str], *arguments: str) -> str:
    """For the short questions. Nothing of a video is in the answer."""
    try:
        answer = subprocess.run(
            [docker, *arguments],
            check=False,
            env=environment,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=DOCKER_TIMEOUT_SECONDS,
            text=True,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        logger.error("Docker does not answer (%s): %s", arguments[0], type(error).__name__)
        raise DecoderUnavailableError from None
    if answer.returncode != 0:
        logger.error("Docker refused (%s) with exit code %s", arguments[0], answer.returncode)
        raise DecoderUnavailableError
    return answer.stdout


def _mount(path: Path) -> list[str]:
    """Only this one path, and for reading only. It is the storage directory and a checked key."""
    is_safe = not any(character in str(path) for character in ',"\n\r')
    if not is_safe:
        # Docker would read the rest of the path as further options.
        raise DecoderNotReadyError("The path of VIDEO_STORAGE_DIR must not contain a comma, a quote or a line break.")
    return ["--mount", f"type=bind,source={path},target={VIDEO_IN_THE_CONTAINER},readonly"]


def _file_space(max_file_bytes: int) -> list[str]:
    """In the memory of the container, and gone with it. Nothing is written on the disk of this computer."""
    if max_file_bytes == 0:
        return []
    size = round(max_file_bytes * EXTRA_FILE_SPACE)
    return ["--tmpfs", f"/out:rw,noexec,nosuid,nodev,size={size},mode=1777"]
