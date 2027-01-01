"""Decoders for tests. In the application, a video is only ever decoded in a container.

Most tests are about what is done with the pictures and the sound, and start ffmpeg thousands of times. They
use the one of this computer, without any isolation, for videos that they have made themselves. It is started
by the same script as in the container, so that the way back is the same: exit codes, files and all.

TEST_DECODER=container runs the same tests in containers (docs/TESTING.md).
"""

import os
from collections.abc import Iterator
from contextlib import contextmanager
from functools import cache
from pathlib import Path
from tempfile import TemporaryDirectory

from app.decoding.container_sandbox import ContainerLimits, ContainerSandbox, open_container_sandbox
from app.decoding.decoder import Decoder, DecoderRun, RunState, Sandbox
from app.indexing.external_program import find_required_program

REPOSITORY = Path(__file__).resolve().parents[2]
RUN_DECODER = REPOSITORY / "infra" / "decoder" / "run-decoder"
IMAGE = "visual-memory-decoder:1"
LIMITS = ContainerLimits(memory_bytes=3 * 1024**3, cpus=4)


class LocalSandbox:
    """No sandbox at all. ffprobe and ffmpeg can be replaced by programs that a test has written."""

    identity = "ffmpeg of this computer"

    def __init__(self, ffmpeg: str | None = None, ffprobe: str | None = None) -> None:
        self._stand_ins = {name: file for name, file in (("ffmpeg", ffmpeg), ("ffprobe", ffprobe)) if file is not None}
        # Where the real ones are, for those that are not replaced.
        real_programs = {os.path.dirname(find_required_program(name)) for name in ("ffmpeg", "ffprobe")}
        self._path = ":".join([*real_programs, "/usr/bin", "/bin"])

    def path_of(self, video: Path) -> str:
        return str(video)

    def remove_abandoned(self) -> None:
        pass

    @contextmanager
    def prepare(
        self, arguments: list[str], video: Path, max_seconds: float, max_file_bytes: int
    ) -> Iterator[DecoderRun]:
        with TemporaryDirectory(ignore_cleanup_errors=True) as directory:
            programs, output = Path(directory, "bin"), Path(directory, "out")
            programs.mkdir()
            output.mkdir()
            for name, stand_in in self._stand_ins.items():
                # A script and not a link, so that the stand-in is started under its own name. Only where it is
                # needed: macOS looks at every new program, which takes longer than the program itself.
                (programs / name).write_text(f'#!/bin/sh\nexec "{stand_in}" "$@"\n')
                (programs / name).chmod(0o755)
            # macOS would otherwise add files with its own attributes to the archive.
            environment = {"PATH": f"{programs}:{self._path}", "COPYFILE_DISABLE": "1"}
            yield DecoderRun(["/bin/sh", str(RUN_DECODER), *arguments], environment, lambda: RunState.RUNNING, output)


@cache
def container_sandbox() -> ContainerSandbox:
    return open_container_sandbox(IMAGE, LIMITS, owner=f"tests-{os.getpid()}", storage_dir=Path("/"))


def a_decoder(ffmpeg: str | None = None, ffprobe: str | None = None) -> Decoder:
    """The one of this computer, unless the whole run is to use containers. A stand-in never runs in one."""
    return Decoder(a_sandbox(ffmpeg, ffprobe))


def a_sandbox(ffmpeg: str | None = None, ffprobe: str | None = None) -> Sandbox:
    has_a_stand_in = ffmpeg is not None or ffprobe is not None
    if os.environ.get("TEST_DECODER") == "container" and not has_a_stand_in:
        return container_sandbox()
    return LocalSandbox(ffmpeg, ffprobe)
