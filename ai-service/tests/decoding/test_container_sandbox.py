"""The container in which videos are decoded, with the real Docker and the real image.

A video that takes over the decoder can run anything there. So these tests run what an attacker would, with
the options of every run (docs/ARCHITECTURE.md, Section 6.7).
"""

import json
import platform
import re
import shutil
import signal
import subprocess
import sys
import time
from collections.abc import Callable, Iterator
from pathlib import Path
from threading import Event, Thread, Timer
from uuid import uuid4

import pytest

from app.decoding import container_sandbox
from app.decoding.container_sandbox import (
    DOCKER_VARIABLES,
    OWNER_LABEL,
    ContainerLimits,
    ContainerSandbox,
    DecoderNotReadyError,
    open_container_sandbox,
)
from app.decoding.decoder import Decoder, DecoderCrashedError, DecoderUnavailableError
from app.decoding.received_files import ExpectedFiles
from app.indexing.external_program import LimitedOutput, OutputTooLargeError, ProgramTimeoutError, no_check
from app.indexing.frame_extractor import FrameExtractor
from app.indexing.media_commands import MediaCommand, ffmpeg_command, ffprobe_command
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import ProcessingStoppedError
from tests.decoders import IMAGE, LIMITS
from tests.indexing.media import ffmpeg, make_silent_video

pytestmark = pytest.mark.integration

# Of the kernel, which has other numbers on other processors.
SYSTEM_CALL_PTRACE = 101 if platform.machine() in ("x86_64", "AMD64") else 117
SYSTEM_CALL_SCHEDULER = 144 if platform.machine() in ("x86_64", "AMD64") else 119
# The first process gets the processor only if nobody else wants it (SCHED_IDLE is 5).
LET_THE_CLOCK_WAIT = f"$none = pack(q(i), 0); exit(syscall({SYSTEM_CALL_SCHEDULER}, 1, 5, $none) == 0 ? 0 : 1)"
DEBUGGERS_ARE_LIMITED = "cat /proc/sys/kernel/yama/ptrace_scope 2> /dev/null || echo 0"
DOCKER = shutil.which("docker") or "docker"
MIB = 1024**2
SMALL = ContainerLimits(memory_bytes=256 * MIB, cpus=1)
PICTURES = re.compile(r"\d+\.jpg|report\.txt")
ENDLESS = ["-f", "lavfi", "-i", "testsrc=size=1920x1080:rate=60"]


def docker(*arguments: str) -> str:
    return subprocess.run([DOCKER, *arguments], check=True, capture_output=True, text=True, timeout=60).stdout.strip()


@pytest.fixture
def owner() -> Iterator[str]:
    """Marks the containers of one test. None of them may be left at its end."""
    name = f"test-{uuid4().hex}"
    yield name
    left = containers_of(name)
    for container in left:
        docker("rm", "--force", container)
    assert left == []


def containers_of(owner: str) -> list[str]:
    return docker("ps", "--all", "--quiet", "--no-trunc", "--filter", f"label={OWNER_LABEL}={owner}").split()


def is_running(owner: str) -> bool:
    return "running" in docker("ps", "--filter", f"label={OWNER_LABEL}={owner}", "--format", "{{.State}}")


@pytest.fixture
def sandbox(owner: str) -> ContainerSandbox:
    return open_container_sandbox(IMAGE, LIMITS, owner, Path("/"))


@pytest.fixture
def small_sandbox(owner: str) -> ContainerSandbox:
    return open_container_sandbox(IMAGE, SMALL, owner, Path("/"))


@pytest.fixture
def video(tmp_path: Path) -> Path:
    return make_silent_video(tmp_path / "video.mp4").resolve()


def as_an_attacker(sandbox: ContainerSandbox, video: Path, script: str, seconds: float = 20) -> str:
    """Runs the script with the options of every run, in the place of ffmpeg."""
    options = [*container_sandbox._mount(video), *container_sandbox._file_space(10 * MIB)]
    container = sandbox._create(options, seconds, ["/bin/sh", "-c", script])
    command = [DOCKER, "start", "--attach", container]
    return subprocess.run(command, capture_output=True, text=True, timeout=60, check=False).stdout.strip()


def wait_until(condition: Callable[[], bool], seconds: float = 30) -> None:
    deadline = time.monotonic() + seconds
    while not condition():
        assert time.monotonic() < deadline, "this never happened"
        time.sleep(0.05)


# --- What the container may not do -----------------------------------------------------------------


ATTACKS = [
    pytest.param("echo x > /usr/local/bin/run-decoder", id="change the image"),
    pytest.param("echo x > /tmp/file", id="write outside of its directory"),
    pytest.param("echo x >> /in/video", id="change the video"),
    pytest.param("chmod 777 /in/video", id="change the rights of the video"),
    pytest.param("setpriv --reuid=0 true", id="be root"),
    pytest.param("cp /bin/true /out/program && /out/program", id="run a program that it has brought along"),
    pytest.param("test -e /sys/class/net/eth0", id="have a network"),
    pytest.param(f"perl -e '{LET_THE_CLOCK_WAIT}'", id="let the program that ends it wait for ever"),
    pytest.param("renice -n 1 1", id="lower the priority of that program"),
]


def with_the_answer(attempt: str) -> str:
    return f"if ({attempt}) > /dev/null 2>&1; then echo done; else echo refused; fi"


@pytest.mark.parametrize("attempt", ATTACKS)
def test_an_attacker_cannot(sandbox: ContainerSandbox, video: Path, attempt: str) -> None:
    before = video.read_bytes()

    assert as_an_attacker(sandbox, video, with_the_answer(attempt)) == "refused"
    assert video.read_bytes() == before


@pytest.mark.parametrize("attempt", ATTACKS)
def test_each_attack_would_work_without_the_restrictions(video: Path, attempt: str) -> None:
    """Otherwise the test above would prove nothing."""
    copy = shutil.copy(video, video.with_name("copy.mp4"))
    no_restrictions = ["--rm", "--user", "0:0", "--volume", f"{copy}:/in/video", "--entrypoint", "/bin/sh"]

    assert docker("run", *no_restrictions, IMAGE, "-c", with_the_answer(attempt)) == "done"


def test_a_decoder_that_was_taken_over_cannot_outlive_its_time(
    sandbox: ContainerSandbox, video: Path, owner: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(container_sandbox, "EXTRA_LIFE_SECONDS", 1)
    stop_the_clock = f"$SIG{{CHLD}} = 'IGNORE'; syscall({SYSTEM_CALL_PTRACE}, 16, 1, 0, 0); sleep 600"
    docker("start", sandbox._create([], 1, ["/usr/bin/perl", "-e", stop_the_clock]))

    wait_until(lambda: containers_of(owner) == [], seconds=15)


def test_a_hundred_busy_programs_cannot_hide_the_end_from_the_clock(
    small_sandbox: ContainerSandbox, video: Path, owner: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(container_sandbox, "EXTRA_LIFE_SECONDS", 2)
    first_the_priority = f"$none = pack(q(i), 0); syscall({SYSTEM_CALL_SCHEDULER}, 1, 5, $none)"
    then_a_hundred = f"{first_the_priority}; for (1..100) {{ fork or do {{ 1 while 1 }} }}; 1 while 1"
    docker("start", small_sandbox._create([], 1, ["/usr/bin/perl", "-e", then_a_hundred]))

    wait_until(lambda: containers_of(owner) == [], seconds=25)


def test_with_an_ordinary_clock_it_could(video: Path, owner: str) -> None:
    """The control of the test above. Some systems forbid such a debugger everywhere, and then it shows nothing."""
    debuggers = docker("run", "--rm", "--entrypoint", "/bin/sh", IMAGE, "-c", DEBUGGERS_ARE_LIMITED)
    if debuggers != "0":
        pytest.skip("this kernel does not let a program control its parent")
    stop_the_clock = f"$SIG{{CHLD}} = 'IGNORE'; syscall({SYSTEM_CALL_PTRACE}, 16, 1, 0, 0); sleep 600"
    ordinary = ["--rm", "--label", f"{OWNER_LABEL}={owner}", "--entrypoint", "/usr/bin/timeout"]
    container = docker("run", "--detach", *ordinary, IMAGE, "--signal=KILL", "1", "/usr/bin/perl", "-e", stop_the_clock)

    time.sleep(3)

    assert containers_of(owner) == [container]
    docker("rm", "--force", container)


def test_docker_itself_was_asked_for_the_right_things(sandbox: ContainerSandbox, video: Path) -> None:
    """What cannot be seen from inside."""
    container = sandbox._create(container_sandbox._mount(video), 1, ["/bin/true"])
    try:
        [found] = json.loads(docker("inspect", container))
    finally:
        docker("rm", "--force", container)

    assert found["HostConfig"]["LogConfig"]["Type"] == "none"
    assert found["HostConfig"]["AutoRemove"]
    assert [mount["RW"] for mount in found["Mounts"]] == [False]
    # Not a name: that could belong to another image tomorrow.
    assert sandbox._image_id == found["Image"]
    assert found["Image"].startswith("sha256:")


def test_an_image_that_is_missing_is_never_downloaded(owner: str) -> None:
    sandbox = open_container_sandbox(IMAGE, LIMITS, owner, Path("/"))
    asked: list[tuple[str, ...]] = []
    sandbox._ask_docker = lambda *arguments: asked.append(arguments) or "id"

    sandbox._create([], 1, ["/bin/true"])

    [arguments] = asked
    assert arguments[arguments.index("--pull") + 1] == "never"


def test_an_attacker_finds_no_other_video_no_secret_and_no_name(
    sandbox: ContainerSandbox, video: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", "PRIVATE-PASSWORD")
    # Docker hands these on by itself, from the settings of the user.
    settings = video.parent / "docker-settings"
    settings.mkdir()
    proxy = {"httpProxy": "http://user:PRIVATE-PASSWORD@proxy:1", "httpsProxy": "http://user:PRIVATE-PASSWORD@proxy:1"}
    (settings / "config.json").write_text(json.dumps({"proxies": {"default": proxy}}))
    host = docker("context", "inspect", "--format", "{{.Endpoints.docker.Host}}")
    sandbox._environment = {"DOCKER_CONFIG": str(settings), "DOCKER_HOST": host}
    shutil.copy(video, video.with_name("another-video.mp4"))

    found = as_an_attacker(sandbox, video, "ls -A /in; env; cat /proc/self/mountinfo | grep ' /in/video '; ls -A /out")

    assert found.splitlines()[0] == "video"
    assert "another-video" not in found
    assert "PRIVATE-PASSWORD" not in found


def test_the_limits_hold(small_sandbox: ContainerSandbox, video: Path) -> None:
    """Memory, processes, files and processor, each tried and not only asked for."""
    memory = as_an_attacker(small_sandbox, video, "perl -e '$x = \"a\" x 600_000_000; print length $x' || echo ended")
    processes = as_an_attacker(
        small_sandbox, video, "i=0; while [ $i -lt 300 ]; do sleep 5 & i=$((i+1)); done 2>/dev/null; echo done"
    )
    files = as_an_attacker(
        small_sandbox, video, "head -c 50000000 /dev/zero > /out/big 2>/dev/null; stat -c %s /out/big"
    )
    processor = as_an_attacker(
        small_sandbox,
        video,
        "for i in 1 2 3 4; do timeout 2 sh -c 'while :; do :; done' & done; wait; "
        "grep usage_usec /sys/fs/cgroup/cpu.stat | cut -d' ' -f2",
    )

    assert memory == "ended"
    assert processes != "done", "the shell could not start all of them"
    assert int(files) <= 12 * MIB
    assert int(processor) < 2_800_000, "four busy processes for two seconds, on one processor"


# --- What the service insists on -------------------------------------------------------------------


def docker_that_leaves_out(folder: Path, *option: str) -> str:
    """Stands in for a Docker that ignores an option without a word."""
    return changed_docker(
        folder,
        f"""
for start in range(len(arguments)):
    if arguments[start:start + {len(option)}] == {list(option)}:
        del arguments[start:start + {len(option)}]
        break
""",
    )


def changed_docker(folder: Path, change: str) -> str:
    """The real one, after a change of the list called arguments."""
    program = folder / "docker"
    program.write_text(
        f"#!{sys.executable}\nimport os, sys\narguments = sys.argv[1:]\n{change}\n"
        f"os.execv({DOCKER!r}, ['docker', *arguments])\n"
    )
    program.chmod(0o755)
    return str(program)


@pytest.mark.parametrize(
    ("option", "complaint"),
    [
        (("--network", "none"), "network"),
        (("--read-only",), "root"),
        (("--cap-drop", "ALL"), "CapBnd"),
        # The image itself names this user too, and "enosys" sets the other one as well.
        (("--user", "65534:65534"), None),
        (("--security-opt", "no-new-privileges"), None),
        (("--memory", str(SMALL.memory_bytes), "--memory-swap", str(SMALL.memory_bytes)), "memory, swap"),
        (("--memory-swap", str(SMALL.memory_bytes)), "swap"),
        (("--pids-limit", "128"), "processes"),
        (("--cpus", "1"), "cpu"),
    ],
    ids=lambda value: value[0] if isinstance(value, tuple) else "",
)
def test_the_service_does_not_start_if_docker_ignores_a_restriction(
    tmp_path: Path, owner: str, option: tuple[str, ...], complaint: str | None
) -> None:
    program = docker_that_leaves_out(tmp_path, *option)
    if complaint is None:
        assert ContainerSandbox(program, IMAGE, SMALL, owner).identity
        return

    with pytest.raises(DecoderNotReadyError, match=complaint):
        ContainerSandbox(program, IMAGE, SMALL, owner)


def test_system_calls_have_to_be_restricted(tmp_path: Path, owner: str) -> None:
    unconfined = 'if arguments[0] == "create": arguments[1:1] = ["--security-opt", "seccomp=unconfined"]'
    program = changed_docker(tmp_path, unconfined)

    with pytest.raises(DecoderNotReadyError, match="Seccomp_filters"):
        ContainerSandbox(program, IMAGE, SMALL, owner)


def test_every_reason_not_to_start_is_named(owner: str, tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    with pytest.raises(DecoderNotReadyError, match=r"image of the decoder is missing.*build-decoder\.sh"):
        open_container_sandbox("visual-memory-decoder:no-such", LIMITS, owner, tmp_path)
    with pytest.raises(DecoderNotReadyError, match="belongs to another version"):
        monkeypatch.setattr(container_sandbox, "EXPECTED_INTERFACE", "2")
        open_container_sandbox(IMAGE, LIMITS, owner, tmp_path)
    monkeypatch.undo()
    with pytest.raises(DecoderNotReadyError, match="less memory"):
        open_container_sandbox(IMAGE, ContainerLimits(2**50, 1), owner, tmp_path)
    with pytest.raises(DecoderNotReadyError, match="comma"):
        open_container_sandbox(IMAGE, LIMITS, owner, tmp_path / "a,readonly=false")
    with pytest.raises(DecoderNotReadyError, match="Docker cannot reach VIDEO_STORAGE_DIR"):
        hides_the_storage = "arguments = [a.replace('type=bind', 'type=wrong') for a in arguments]"
        monkeypatch.setattr(
            container_sandbox, "find_required_program", lambda _: changed_docker(tmp_path, hides_the_storage)
        )
        open_container_sandbox(IMAGE, LIMITS, owner, tmp_path)
    monkeypatch.undo()
    monkeypatch.setenv("DOCKER_HOST", "unix:///no/such/socket")
    with pytest.raises(DecoderNotReadyError, match="Docker does not answer"):
        open_container_sandbox(IMAGE, LIMITS, owner, tmp_path)


def test_a_docker_client_that_does_not_fail_without_its_server_is_understood(
    owner: str, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Version 28.0.4, the one of GitHub's computers, answers like this and with exit code 0."""
    answer = {"MemTotal": 0, "NCPU": 0, "ServerErrors": ["Cannot connect to the Docker daemon"]}
    without_server = f'if arguments[0] == "info":\n    print({json.dumps(answer)!r})\n    sys.exit(0)'
    program = changed_docker(tmp_path, without_server)
    monkeypatch.setattr(container_sandbox, "find_required_program", lambda _: program)

    with pytest.raises(DecoderNotReadyError, match="Docker does not answer"):
        open_container_sandbox(IMAGE, LIMITS, owner, tmp_path)


def test_an_old_image_is_mentioned(
    owner: str, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    monkeypatch.setattr(container_sandbox, "MAX_IMAGE_AGE", container_sandbox.timedelta(0))

    open_container_sandbox(IMAGE, LIMITS, owner, Path("/"))

    assert "is old and may miss security fixes" in caplog.text


# --- Running ffprobe and ffmpeg --------------------------------------------------------------------


def test_output_errors_and_files_come_back(sandbox: ContainerSandbox, video: Path, tmp_path: Path) -> None:
    decoder = Decoder(sandbox)
    answer, errors = LimitedOutput(1000), LimitedOutput(1000)
    question = ffprobe_command(video, ["-show_entries", "format=duration", "-of", "csv=p=0"])
    assert decoder.run(question, 30, answer.add, Event(), errors.add)
    assert (answer.content, errors.content) == (b"2.000000\n", b"")

    no_video = tmp_path / "no-video.mp4"
    no_video.write_bytes(b"rubbish")
    assert not decoder.run(ffprobe_command(no_video, []), 30, answer.add, Event(), errors.add)
    assert b"Invalid data" in errors.content
    # The program knows neither the name nor the place of the file.
    assert b"no-video" not in errors.content

    pictures = tmp_path / "pictures"
    pictures.mkdir()
    expected = ExpectedFiles(PICTURES, 100, 10 * MIB)
    assert decoder.run_to_files(ffmpeg_command(video, [], ["%d.jpg"]), pictures, expected, 30, Event())
    names = {file.name for file in pictures.iterdir()}
    assert {"1.jpg", "2.jpg", "report.txt"} <= names
    assert all((pictures / name).read_bytes().startswith(b"\xff\xd8") for name in names - {"report.txt"})


@pytest.mark.parametrize("reason", ["time", "output", "shutdown", "resources"])
def test_whatever_ends_a_run_early_no_container_is_left(
    sandbox: ContainerSandbox, video: Path, owner: str, reason: str
) -> None:
    decoder, stop_requested, output = Decoder(sandbox), Event(), LimitedOutput(1_000_000)
    endless_output = ("-re", *ENDLESS, "-f", "rawvideo", "pipe:1")
    # The endless picture comes first, and the video is only a second input that nobody uses.
    command = MediaCommand("ffmpeg", video, ("-v", "quiet", *endless_output))
    timeout_seconds, expected = 30.0, ProgramTimeoutError
    handle: Callable[[bytes], None] = lambda _: None
    if reason == "time":
        timeout_seconds = 1.5
    elif reason == "output":
        handle, expected = output.add, OutputTooLargeError
    elif reason == "shutdown":
        Timer(1, stop_requested.set).start()
        expected = ProcessingStoppedError
    else:

        def full_disk(_: bytes) -> None:
            raise OSError("made up")

        handle, expected = full_disk, OSError
    began = time.monotonic()

    with pytest.raises(expected):
        decoder.run(command, timeout_seconds, handle, stop_requested)

    assert containers_of(owner) == []
    assert time.monotonic() - began < 8


def test_a_decoder_without_enough_memory_is_not_the_fault_of_the_video(
    small_sandbox: ContainerSandbox, video: Path
) -> None:
    # To play it backwards, all pictures have to be in memory.
    backwards = ("-f", "lavfi", "-i", "testsrc=size=1920x1080:duration=60", "-vf", "reverse", "-f", "null", "-")

    with pytest.raises(DecoderCrashedError):
        Decoder(small_sandbox).run(
            MediaCommand("ffmpeg", video, ("-v", "quiet", *backwards)), 60, lambda _: None, Event()
        )


def test_a_long_video_without_a_cut_needs_little_memory(
    small_sandbox: ContainerSandbox, video: Path, tmp_path: Path
) -> None:
    """ffmpeg must not collect the pictures until the next cut: here they would need 400 MB."""
    seconds = 150
    scene = ["-f", "lavfi", "-i", f"testsrc2=size=1280x720:rate=2:duration={seconds}"]
    ffmpeg(*scene, "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", video)
    decoder = Decoder(small_sandbox)
    facts = VideoProbe(decoder, 30, 60).read(video, Event())
    whole_video = (0, seconds * 1000)
    target = tmp_path / "pictures"
    target.mkdir()

    found = FrameExtractor(decoder, look_ms=500, max_side=1280).extract(
        video, facts, whole_video, 0, target, 200 * MIB, 60, Event(), no_check
    )

    assert len(found.files) == 2 * seconds
    assert found.cuts_ms == {0}
    assert found.seconds_seen == set(range(seconds))


def test_files_that_are_too_large_end_in_the_container(
    small_sandbox: ContainerSandbox, video: Path, tmp_path: Path
) -> None:
    """They never reach the disk of this computer."""
    expected = ExpectedFiles(PICTURES, 100_000, 5 * MIB)
    many = ("-f", "lavfi", "-i", "testsrc=size=1920x1080:rate=30:duration=60", "%d.jpg")
    target = tmp_path / "pictures"
    target.mkdir()

    with pytest.raises(OutputTooLargeError):
        Decoder(small_sandbox).run_to_files(
            MediaCommand("ffmpeg", video, ("-v", "quiet", *many)), target, expected, 60, Event()
        )

    assert list(target.iterdir()) == []


# --- When Docker or the service fails --------------------------------------------------------------


def test_a_storage_that_was_replaced_is_found(sandbox: ContainerSandbox, tmp_path: Path, owner: str) -> None:
    """Like after a backup was restored. Docker Desktop on macOS remembers the directory of before."""
    videos = tmp_path.resolve() / "storage" / "videos"
    videos.mkdir(parents=True)
    question = ["-show_entries", "format=duration", "-of", "csv=p=0"]
    decoder = Decoder(sandbox)
    assert decoder.run(ffprobe_command(make_silent_video(videos / "1.mp4"), question), 30, lambda _: None, Event())

    videos.parent.rename(tmp_path / "before")
    videos.mkdir(parents=True)

    assert decoder.run(ffprobe_command(make_silent_video(videos / "2.mp4"), question), 30, lambda _: None, Event())
    assert containers_of(owner) == []


def test_without_docker_the_video_is_not_blamed(
    sandbox: ContainerSandbox, video: Path, caplog: pytest.LogCaptureFixture
) -> None:
    sandbox._environment = {"DOCKER_HOST": "unix:///no/such/socket"}

    with pytest.raises(DecoderUnavailableError):
        Decoder(sandbox).run(ffprobe_command(video, []), 30, lambda _: None, Event())

    assert str(video) not in caplog.text


def test_a_container_that_docker_is_just_removing_is_no_problem(
    sandbox: ContainerSandbox, video: Path, tmp_path: Path, owner: str
) -> None:
    """The program ended by itself in the same moment as the service wanted to end it."""
    program = tmp_path / "docker"
    program.write_text(f'#!/bin/sh\n{DOCKER} "$@"; code=$?\ncase "$1" in rm) exit 1 ;; esac\nexit $code\n')
    program.chmod(0o755)
    sandbox._docker = str(program)

    with pytest.raises(OutputTooLargeError):
        Decoder(sandbox).run(ffprobe_command(video, ["-h"]), 30, LimitedOutput(10).add, Event())

    assert containers_of(owner) == []


def docker_that_hangs(folder: Path, *subcommands: str) -> str:
    program = folder / "docker"
    program.write_text(f'#!/bin/sh\ncase "$1" in {"|".join(subcommands)}) exec sleep 60 ;; esac\nexec {DOCKER} "$@"\n')
    program.chmod(0o755)
    return str(program)


def test_a_container_that_cannot_be_removed_counts_and_no_other_one_starts(
    sandbox: ContainerSandbox, video: Path, tmp_path: Path, owner: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Otherwise one video could be tried for ever, and leave another container behind each time."""
    monkeypatch.setattr(container_sandbox, "SECONDS_TO_DISAPPEAR", 0.5)
    monkeypatch.setattr(container_sandbox, "DOCKER_TIMEOUT_SECONDS", 2)
    sandbox._docker = docker_that_hangs(tmp_path, "rm")
    endless = MediaCommand("ffmpeg", video, ("-v", "quiet", "-re", *ENDLESS, "-f", "null", "-"))

    with pytest.raises(DecoderCrashedError):
        Decoder(sandbox).run(endless, 1, lambda _: None, Event())
    with pytest.raises(DecoderUnavailableError):
        Decoder(sandbox).run(ffprobe_command(video, []), 10, lambda _: None, Event())
    assert len(containers_of(owner)) == 1

    sandbox._docker = DOCKER
    assert Decoder(sandbox).run(ffprobe_command(video, []), 10, lambda _: None, Event())
    assert containers_of(owner) == []


def test_a_container_that_does_not_start_is_not_a_video_that_takes_too_long(
    sandbox: ContainerSandbox, video: Path, tmp_path: Path, owner: str
) -> None:
    sandbox._docker = docker_that_hangs(tmp_path, "start")

    with pytest.raises(DecoderUnavailableError):
        Decoder(sandbox).run(ffprobe_command(video, []), 2, lambda _: None, Event())

    assert containers_of(owner) == []


def test_a_docker_that_hangs_is_not_a_video_that_takes_too_long(
    sandbox: ContainerSandbox, video: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, owner: str
) -> None:
    monkeypatch.setattr(container_sandbox, "DOCKER_TIMEOUT_SECONDS", 2)
    sandbox._docker = docker_that_hangs(tmp_path, "start", "rm")

    with pytest.raises(DecoderUnavailableError):
        Decoder(sandbox).run(ffprobe_command(video, []), 1, lambda _: None, Event())

    # The container was created and never started. The next service removes it.
    sandbox._docker = DOCKER
    assert len(containers_of(owner)) == 1
    sandbox.remove_abandoned()


def docker_that_loses_the_container(folder: Path, what_happens: str) -> str:
    """Its "start" never returns, like once in thousands of runs of Docker Desktop. Notes what it is asked."""
    program = folder / "docker"
    program.write_text(
        f"""#!/bin/sh
echo "$1" >> '{folder}/asked'
if [ "$1" = start ]; then {what_happens}; exec sleep 60; fi
if [ -e '{folder}/away' ]; then exit 1; fi
if [ -e '{folder}/silent' ]; then exec sleep 60; fi
if [ -e '{folder}/without-a-list' ] && [ "$1" = ps ]; then exit 1; fi
exec {DOCKER} "$@"
"""
    )
    program.chmod(0o755)
    return str(program)


@pytest.mark.parametrize(
    "what_happens",
    [
        pytest.param(f'{DOCKER} "$@"', id="it has ended by itself"),
        pytest.param(f'{DOCKER} rm --force "$3"', id="somebody has removed it"),
    ],
)
def test_a_container_that_is_gone_is_not_a_video_that_takes_too_long(
    sandbox: ContainerSandbox, video: Path, tmp_path: Path, owner: str, what_happens: str
) -> None:
    sandbox._docker = docker_that_loses_the_container(tmp_path, what_happens)

    with pytest.raises(DecoderCrashedError):
        Decoder(sandbox).run(ffprobe_command(video, []), 6, lambda _: None, Event())

    # The next attempt is the business of the worker, and not of the decoder.
    assert (tmp_path / "asked").read_text().split().count("start") == 1
    assert containers_of(owner) == []
    sandbox._docker = DOCKER
    assert Decoder(sandbox).run(ffprobe_command(video, []), 30, lambda _: None, Event())


@pytest.mark.parametrize(
    ("docker_is", "left"),
    [
        pytest.param("away", 1, id="it is away"),
        pytest.param("silent", 1, id="it does not answer"),
        pytest.param("without-a-list", 0, id="it cannot say what the container does, and can remove it"),
    ],
)
def test_without_an_answer_from_docker_the_video_is_not_blamed_for_the_time(
    sandbox: ContainerSandbox,
    video: Path,
    tmp_path: Path,
    owner: str,
    monkeypatch: pytest.MonkeyPatch,
    docker_is: str,
    left: int,
) -> None:
    monkeypatch.setattr(container_sandbox, "DOCKER_TIMEOUT_SECONDS", 3)
    sandbox._docker = docker_that_loses_the_container(
        tmp_path, f"{DOCKER} start \"$3\"; touch '{tmp_path}/{docker_is}'"
    )
    endless = MediaCommand("ffmpeg", video, ("-v", "quiet", "-re", *ENDLESS, "-f", "null", "-"))
    began = time.monotonic()

    with pytest.raises(DecoderCrashedError):
        Decoder(sandbox).run(endless, 6, lambda _: None, Event())

    assert time.monotonic() - began < 30
    assert len(containers_of(owner)) == left
    sandbox._docker = DOCKER
    assert Decoder(sandbox).run(ffprobe_command(video, []), 30, lambda _: None, Event())
    assert containers_of(owner) == []


@pytest.mark.parametrize(
    ("docker_is", "expected", "left"),
    [
        pytest.param("there", ProcessingStoppedError, 0, id="Docker answers"),
        # Also an end that does not count, so that a shutdown can never use up the last attempt.
        pytest.param("away", DecoderUnavailableError, 1, id="Docker is away"),
    ],
)
def test_a_shutdown_never_costs_an_attempt(
    sandbox: ContainerSandbox,
    video: Path,
    tmp_path: Path,
    owner: str,
    docker_is: str,
    expected: type[Exception],
    left: int,
) -> None:
    sandbox._docker = docker_that_loses_the_container(
        tmp_path, f"{DOCKER} start \"$3\"; touch '{tmp_path}/{docker_is}'"
    )
    endless = MediaCommand("ffmpeg", video, ("-v", "quiet", "-re", *ENDLESS, "-f", "null", "-"))
    stop_requested = Event()

    def stop_once_it_runs() -> None:
        wait_until((tmp_path / docker_is).exists)
        stop_requested.set()

    Thread(target=stop_once_it_runs).start()
    with pytest.raises(expected):
        Decoder(sandbox).run(endless, 30, lambda _: None, stop_requested)

    assert len(containers_of(owner)) == left
    sandbox._docker = DOCKER
    sandbox.remove_abandoned()


SERVICE = """
import sys
from pathlib import Path
from threading import Event
from app.decoding.container_sandbox import open_container_sandbox
from app.decoding.decoder import Decoder
from app.indexing.media_commands import MediaCommand
from tests.decoders import IMAGE, LIMITS

sandbox = open_container_sandbox(IMAGE, LIMITS, sys.argv[1], Path("/"))
endless = ("-v", "quiet", "-re", "-f", "lavfi", "-i", "testsrc", "-f", "null", "-")
print("ready", flush=True)
while True:
    Decoder(sandbox).run(MediaCommand("ffmpeg", Path(sys.argv[2]), endless), 60, lambda _: None, Event())
"""


def killed_service(owner: str, video: Path, seconds_after_the_start: float | None) -> None:
    """A service of its own, killed (SIGKILL) while it creates or starts a container, or while that runs."""
    service = subprocess.Popen(
        [sys.executable, "-c", SERVICE, owner, str(video)],
        cwd=Path(__file__).parents[2],
        stdout=subprocess.PIPE,
        text=True,
    )
    assert service.stdout.readline() == "ready\n"
    if seconds_after_the_start is None:
        wait_until(lambda: is_running(owner))
    else:
        time.sleep(seconds_after_the_start)
    service.send_signal(signal.SIGKILL)
    service.wait()
    service.stdout.close()


@pytest.mark.parametrize("seconds_after_the_start", [0.0, 0.03, 0.08, 0.15, 0.3, None])
def test_what_a_killed_service_leaves_is_removed_and_nothing_else(
    sandbox: ContainerSandbox, video: Path, owner: str, seconds_after_the_start: float | None
) -> None:
    of_somebody_else = docker("create", "--label", f"{OWNER_LABEL}=another-service", IMAGE, "60", "sleep", "60")
    without_a_label = docker("create", IMAGE, "60", "sleep", "60")
    try:
        killed_service(owner, video, seconds_after_the_start)
        time.sleep(1)  # Docker may still finish what it was asked for.

        sandbox.remove_abandoned()

        assert containers_of(owner) == []
        everything = docker("ps", "--all", "--quiet", "--no-trunc").split()
        assert {of_somebody_else, without_a_label} <= set(everything)
    finally:
        docker("rm", "--force", of_somebody_else, without_a_label)


def test_an_abandoned_container_ends_by_itself(
    sandbox: ContainerSandbox, video: Path, owner: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(container_sandbox, "EXTRA_LIFE_SECONDS", 2)
    container = sandbox._create([], 1, ["/bin/sleep", "600"])
    docker("start", container)
    assert containers_of(owner) == [container]

    wait_until(lambda: containers_of(owner) == [], seconds=15)


def test_a_container_that_somebody_else_ended_counts_as_a_crash(
    sandbox: ContainerSandbox, video: Path, owner: str
) -> None:
    def kill_it() -> None:
        wait_until(lambda: is_running(owner))
        docker("kill", *containers_of(owner))

    Timer(0.5, kill_it).start()
    endless_output = ("-v", "quiet", "-re", *ENDLESS, "-f", "null", "-")

    with pytest.raises(DecoderCrashedError):
        Decoder(sandbox).run(MediaCommand("ffmpeg", video, endless_output), 30, lambda _: None, Event())
    wait_until(lambda: containers_of(owner) == [])


def test_docker_gets_no_other_variable_of_the_service(
    sandbox: ContainerSandbox, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", "PRIVATE-PASSWORD")
    program = tmp_path / "docker"
    program.write_text("#!/bin/sh\n/usr/bin/env\n")
    program.chmod(0o755)

    seen = container_sandbox.ask_docker(str(program), sandbox._environment, "ps")

    names = {line.split("=")[0] for line in seen.splitlines()}
    assert names - {"PWD", "SHLVL", "_", "OLDPWD", "__CF_USER_TEXT_ENCODING"} <= set(DOCKER_VARIABLES)
