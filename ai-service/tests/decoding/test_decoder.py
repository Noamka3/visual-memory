"""What each end of a run means, with a small script in the place of the container."""

import re
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from threading import Event

import pytest

from app.decoding.decoder import Decoder, DecoderCrashedError, DecoderRun, DecoderUnavailableError, RunState
from app.decoding.received_files import ExpectedFiles
from app.indexing.external_program import OutputTooLargeError, ProgramTimeoutError
from app.indexing.media_commands import MediaCommand
from tests.decoding.test_received_files import archive_of

COMMAND = MediaCommand("ffmpeg", Path("video.mp4"), ("-v", "quiet"), ("-f", "null", "-"))
EXPECTED = ExpectedFiles(re.compile(r"\d+\.jpg|report\.txt"), max_count=5, max_bytes=1000)


class ScriptSandbox:
    identity = "a script"

    def __init__(self, script: str, state: RunState = RunState.ENDED, program: str = "/bin/sh") -> None:
        self._command = [program, "-c", script]
        self._state = state
        self.asked: list[str] = []

    def path_of(self, video: Path) -> str:
        return f"/elsewhere/{video.name}"

    def remove_abandoned(self) -> None:
        pass

    @contextmanager
    def prepare(
        self, arguments: list[str], video: Path, max_seconds: float, max_file_bytes: int
    ) -> Iterator[DecoderRun]:
        self.asked = arguments
        yield DecoderRun(self._command, {}, lambda: self._state)


def run(sandbox: ScriptSandbox, seconds: float = 10) -> bool:
    return Decoder(sandbox).run(COMMAND, seconds, lambda _: None, Event())


def run_to_files(sandbox: ScriptSandbox, directory: Path) -> bool:
    return Decoder(sandbox).run_to_files(COMMAND, directory, EXPECTED, 10, Event())


def test_the_program_gets_its_arguments_and_the_place_where_it_finds_the_video() -> None:
    sandbox = ScriptSandbox("exit 0")

    run(sandbox)

    assert sandbox.asked == [*["stdout", "ffmpeg", "-v", "quiet", "-i", "file:/elsewhere/video.mp4", "-f", "null", "-"]]


def test_success_and_failure_are_told_apart() -> None:
    assert run(ScriptSandbox("exit 0"))
    assert not run(ScriptSandbox("exit 64"))


@pytest.mark.parametrize("code", [65, 66, 1, 125, 126, 127, 137, 255])
def test_a_decoder_that_ran_and_did_not_behave_has_crashed(code: int) -> None:
    """The attempt counts. A video could make the decoder end with any code, and be tried for ever."""
    with pytest.raises(DecoderCrashedError):
        run(ScriptSandbox(f"exit {code}"))


@pytest.mark.parametrize("code", [1, 125, 126, 127])
def test_a_decoder_that_never_ran_says_nothing_about_the_video(code: int) -> None:
    with pytest.raises(DecoderUnavailableError):
        run(ScriptSandbox(f"exit {code}", RunState.NOT_STARTED))
    with pytest.raises(DecoderUnavailableError):
        run(ScriptSandbox("exit 0", program="/no/such/docker"))


@pytest.mark.parametrize(
    ("state", "expected"),
    [
        (RunState.NOT_STARTED, DecoderUnavailableError),
        (RunState.RUNNING, ProgramTimeoutError),
        (RunState.ENDED, DecoderCrashedError),
        (RunState.UNKNOWN, DecoderCrashedError),
    ],
)
def test_only_a_decoder_that_still_works_takes_too_long(state: RunState, expected: type[Exception]) -> None:
    """A video that takes too long fails for good. Docker can also miss that the decoder has ended."""
    with pytest.raises(expected):
        run(ScriptSandbox("exec sleep 60", state), seconds=0.3)


def test_what_arrived_before_the_time_was_over_is_not_used(tmp_path: Path) -> None:
    """All files were sent, but nobody has said that the decoder succeeded."""
    incoming = tmp_path / "incoming"
    incoming.mkdir()
    (tmp_path / "sent").write_bytes(archive_of(("1.jpg", b"a"), ("report.txt", b"b")))
    sandbox = ScriptSandbox(f"cat '{tmp_path}/sent'; exec sleep 60")

    with pytest.raises(DecoderCrashedError):
        Decoder(sandbox).run_to_files(COMMAND, incoming, EXPECTED, 1, Event())

    assert (incoming / "1.jpg").read_bytes() == b"a"


def test_files_without_room_are_too_large(tmp_path: Path) -> None:
    with pytest.raises(OutputTooLargeError):
        run_to_files(ScriptSandbox("exit 67"), tmp_path)


def sends(content: bytes, folder: Path) -> ScriptSandbox:
    (folder / "sent").write_bytes(content)
    return ScriptSandbox(f"cat '{folder}/sent'")


def test_files_arrive(tmp_path: Path) -> None:
    incoming = tmp_path / "incoming"
    incoming.mkdir()

    assert run_to_files(sends(archive_of(("1.jpg", b"a"), ("report.txt", b"b")), tmp_path), incoming)

    assert {file.name: file.read_bytes() for file in incoming.iterdir()} == {"1.jpg": b"a", "report.txt": b"b"}


@pytest.mark.parametrize("problem", ["nothing", "half", "no report", "rubbish"])
def test_a_success_without_all_files_is_no_success(tmp_path: Path, problem: str) -> None:
    whole = archive_of(("1.jpg", b"a" * 800), ("report.txt", b"b"))
    sent = {
        "nothing": b"",
        "half": whole[:1000],
        "no report": archive_of(("1.jpg", b"a")),
        "rubbish": b"rubbish" * 500,
    }[problem]
    incoming = tmp_path / "incoming"
    incoming.mkdir()

    with pytest.raises(DecoderCrashedError):
        run_to_files(sends(sent, tmp_path), incoming)


def test_a_problem_of_our_own_disk_is_not_one_of_the_decoder(tmp_path: Path) -> None:
    with pytest.raises(FileNotFoundError):
        run_to_files(sends(archive_of(("report.txt", b"b")), tmp_path), tmp_path / "gone")
