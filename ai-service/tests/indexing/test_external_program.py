"""The programs of these tests are small Python scripts that misbehave in one way each."""

import os
import resource
import signal
import sys
import time
from collections.abc import Callable
from pathlib import Path
from threading import Event, Timer

import pytest

from app.indexing import external_program
from app.indexing.external_program import (
    READ_SIZE,
    ProgramTimeoutError,
    RequiredProgramMissingError,
    find_required_program,
    run_program,
)
from app.jobs.errors import ProcessingStoppedError

ENOUGH_SECONDS = 20
SHORT_LIMIT_SECONDS = 0.5
CLEAN_UP_MARGIN_SECONDS = 2


def ignore_output(_: bytes) -> None:
    pass


def run_script(
    script: str,
    timeout_seconds: float = ENOUGH_SECONDS,
    handle_output: Callable[[bytes], None] = ignore_output,
    stop_requested: Event | None = None,
    handle_errors: Callable[[bytes], None] | None = None,
) -> int:
    command = [sys.executable, "-c", script]
    return run_program(command, timeout_seconds, handle_output, stop_requested or Event(), handle_errors=handle_errors)


def is_running(pid: int) -> bool:
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    return not is_zombie(pid)


def is_zombie(pid: int) -> bool:
    """In a container, a killed grandchild can stay in the process table until its new parent notices."""
    return os.popen(f"ps -o stat= -p {pid}").read().strip().startswith("Z")


def assert_ends(pids: list[int]) -> None:
    deadline = time.monotonic() + CLEAN_UP_MARGIN_SECONDS
    while any(is_running(pid) for pid in pids):
        assert time.monotonic() < deadline, "a process is still running"
        time.sleep(0.02)


def test_the_output_and_the_exit_code_are_returned() -> None:
    pieces = []

    exit_code = run_script("import sys; print('hello'); sys.exit(3)", handle_output=pieces.append)

    assert b"".join(pieces) == b"hello\n"
    assert exit_code == 3


def test_a_program_ended_by_a_signal_has_a_negative_exit_code() -> None:
    # SIGKILL and not a crash signal such as SIGSEGV, for which macOS opens a window on every run.
    assert run_script("import os, signal; os.kill(os.getpid(), signal.SIGKILL)") == -signal.SIGKILL


@pytest.mark.parametrize(
    "script",
    [
        pytest.param("import time; time.sleep(60)", id="no output"),
        pytest.param(
            "import sys, time; sys.stdout.write('half a line'); sys.stdout.flush(); time.sleep(60)",
            id="incomplete line",
        ),
        pytest.param("while True: print('x' * 1000)", id="endless output"),
        pytest.param("import os, time; os.close(1); time.sleep(60)", id="closed its output and goes on"),
        pytest.param(
            "import signal, time; signal.signal(signal.SIGTERM, signal.SIG_IGN); time.sleep(60)",
            id="ignores a polite request to end",
        ),
    ],
)
def test_the_time_limit_holds_whatever_the_program_does(script: str) -> None:
    began = time.monotonic()

    with pytest.raises(ProgramTimeoutError):
        run_script(script, timeout_seconds=SHORT_LIMIT_SECONDS)

    assert time.monotonic() - began < SHORT_LIMIT_SECONDS + CLEAN_UP_MARGIN_SECONDS


START_A_CHILD_AND_WAIT = """
import os, subprocess, sys, time
child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
print(os.getpid(), child.pid, flush=True)
time.sleep(60)
"""


@pytest.mark.parametrize("reason", ["timeout", "shutdown", "refused output"])
def test_the_program_and_its_children_are_ended(reason: str) -> None:
    pids = []
    stop_requested = Event()

    def remember_pids(piece: bytes) -> None:
        pids.extend(int(pid) for pid in piece.split())
        if reason == "shutdown":
            stop_requested.set()
        if reason == "refused output":
            raise ValueError("refused")

    expected_error = {
        "timeout": ProgramTimeoutError,
        "shutdown": ProcessingStoppedError,
        "refused output": ValueError,
    }[reason]
    with pytest.raises(expected_error):
        run_script(START_A_CHILD_AND_WAIT, 1, remember_pids, stop_requested)

    assert len(pids) == 2
    assert_ends(pids)


def test_the_reason_to_stop_is_not_lost_if_the_program_ends_at_the_same_moment() -> None:
    def refuse_after_the_end(_: bytes) -> None:
        time.sleep(0.5)  # by then the program has ended by itself
        raise ValueError("the real reason")

    with pytest.raises(ValueError, match="the real reason"):
        run_script("print('done')", handle_output=refuse_after_the_end)


def test_resources_are_checked_while_the_program_runs() -> None:
    checks = []

    def refuse_the_third_time() -> None:
        checks.append(1)
        if len(checks) == 3:
            raise ValueError("too much")

    command = [sys.executable, "-c", "import time; time.sleep(60)"]
    with pytest.raises(ValueError, match="too much"):
        run_program(command, ENOUGH_SECONDS, ignore_output, Event(), refuse_the_third_time)


def test_a_program_that_cannot_be_killed_does_not_block_the_service(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    """Like a program that waits for a dead disk. Here the signal is simply not sent."""
    pids = []
    monkeypatch.setattr(external_program, "MAX_SECONDS_TO_END", 0.2)
    monkeypatch.setattr(external_program.os, "killpg", lambda pid, _: pids.append(pid))
    began = time.monotonic()
    try:
        with pytest.raises(ProgramTimeoutError):
            run_script("import time; time.sleep(60)", timeout_seconds=0.1)
        assert time.monotonic() - began < CLEAN_UP_MARGIN_SECONDS
        assert "could not be ended yet" in caplog.text
    finally:
        os.kill(pids[0], signal.SIGKILL)


def test_a_shutdown_is_noticed_while_the_program_prints_nothing() -> None:
    stop_requested = Event()
    Timer(0.2, stop_requested.set).start()
    began = time.monotonic()

    with pytest.raises(ProcessingStoppedError):
        run_script("import time; time.sleep(60)", stop_requested=stop_requested)

    assert time.monotonic() - began < CLEAN_UP_MARGIN_SECONDS


def test_many_error_texts_neither_block_the_program_nor_reach_the_output() -> None:
    pieces = []

    exit_code = run_script(
        "import sys; sys.stderr.write('PRIVATE' * 5_000_000); print('done')", handle_output=pieces.append
    )

    assert (exit_code, b"".join(pieces)) == (0, b"done\n")


def test_error_texts_are_handed_over_apart_from_the_output_if_asked_for() -> None:
    output, errors = bytearray(), bytearray()
    script = "import sys; print('answer'); print('problem', file=sys.stderr); sys.exit(3)"

    exit_code = run_script(script, handle_output=output.extend, handle_errors=errors.extend)

    assert (exit_code, bytes(output), bytes(errors)) == (3, b"answer\n", b"problem\n")


def test_neither_output_nor_error_texts_block_the_program_however_much_there_is_of_both() -> None:
    sizes = {"output": 0, "errors": 0}

    def count(name: str) -> Callable[[bytes], None]:
        def add(piece: bytes) -> None:
            assert len(piece) <= READ_SIZE
            sizes[name] += len(piece)

        return add

    # Written one after the other: a reader that waits for one of the two would never get to the other.
    script = """
import sys
for _ in range(20):
    sys.stderr.buffer.write(b"e" * 1_000_000); sys.stderr.flush()
    sys.stdout.buffer.write(b"o" * 1_000_000); sys.stdout.flush()
"""
    exit_code = run_script(script, handle_output=count("output"), handle_errors=count("errors"))

    assert exit_code == 0
    assert sizes == {"output": 20_000_000, "errors": 20_000_000}


@pytest.mark.parametrize(
    "script",
    [
        "import sys, time; sys.stdout.close(); time.sleep(60)",
        "import os, sys, time; os.close(1); time.sleep(60)",
        "import sys\nwhile True: sys.stderr.write('e' * 1000)",
    ],
    ids=["silent", "output closed", "endless error texts"],
)
def test_the_time_limit_also_holds_while_error_texts_are_read(script: str) -> None:
    began = time.monotonic()

    with pytest.raises(ProgramTimeoutError):
        run_script(script, SHORT_LIMIT_SECONDS, handle_errors=ignore_output)

    assert time.monotonic() - began < SHORT_LIMIT_SECONDS + CLEAN_UP_MARGIN_SECONDS


def test_a_huge_output_is_handed_over_in_small_pieces_and_not_kept() -> None:
    sizes = []
    memory_before = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss

    run_script(
        "import sys\nfor _ in range(200): sys.stdout.write('x' * 1_000_000)",
        handle_output=lambda piece: sizes.append(len(piece)),
    )

    memory_after = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
    unit = 1 if sys.platform == "darwin" else 1024  # macOS reports bytes, Linux kilobytes
    assert sum(sizes) == 200_000_000
    assert max(sizes) <= READ_SIZE
    assert (memory_after - memory_before) * unit < 50_000_000


def test_no_secret_of_this_service_reaches_the_program(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", "made-up-password")
    pieces = []

    run_script("import os; print(sorted(os.environ))", handle_output=pieces.append)

    assert b"AI_DB_PASSWORD" not in b"".join(pieces)


def test_arguments_are_never_read_as_a_shell_command(tmp_path: Path) -> None:
    pieces = []
    hostile = f"$(touch {tmp_path}/pwned); `touch {tmp_path}/pwned`"

    command = [sys.executable, "-c", "import sys; print(sys.argv[1])", hostile]
    run_program(command, ENOUGH_SECONDS, pieces.append, Event())

    assert b"".join(pieces).decode().strip() == hostile
    assert list(tmp_path.iterdir()) == []


def test_repeated_runs_leave_no_open_files_behind() -> None:
    def open_files() -> int:
        return len(os.listdir("/dev/fd"))

    before = open_files()
    # Keeping the failures keeps their processes too, so Python does not close anything by itself.
    failures = []
    for _ in range(5):
        run_script("print('x')")
        with pytest.raises(ProgramTimeoutError) as failure:
            run_script("import time; time.sleep(60)", timeout_seconds=0.05, handle_errors=bytearray().extend)
        failures.append(failure)

    assert open_files() == before


def test_a_missing_program_is_named(tmp_path: Path) -> None:
    with pytest.raises(RequiredProgramMissingError, match="no-such-program"):
        find_required_program("no-such-program")

    not_executable = tmp_path / "ffprobe"
    not_executable.write_text("")
    with pytest.raises(RequiredProgramMissingError):
        find_required_program(str(not_executable))
