"""The whole service with the decoder of the application: containers, and nothing else."""

import os
import shutil
import time
from collections.abc import Callable
from pathlib import Path
from threading import Event
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from app.decoding import container_sandbox
from app.decoding.decoder import DECODER_CRASHED, DecoderCrashedError, DecoderUnavailableError
from app.indexing.video_probe import DAMAGED
from app.jobs.single_worker_lock import create_single_worker_lock
from app.main import create_app
from tests.conftest import THIS_COMPUTER
from tests.indexing.media import make_silent_video
from tests.integration.conftest import IsolatedDatabase

# "sessions" removes the jobs of each test from the database that all tests share.
pytestmark = [pytest.mark.integration, pytest.mark.usefixtures("sessions")]


@pytest.fixture
def storage(tmp_path: Path) -> Path:
    (tmp_path / "storage" / "videos").mkdir(parents=True)
    return (tmp_path / "storage").resolve()


def wait_until(condition: Callable[[], bool], seconds: float = 60) -> None:
    deadline = time.monotonic() + seconds
    while not condition():
        assert time.monotonic() < deadline, "this never happened"
        time.sleep(0.05)


def has_ended(client: TestClient, address: str) -> bool:
    return client.get(address).json()["status"] in ("SUCCEEDED", "FAILED")


def containers_of(owner: str) -> str:
    label = f"label={container_sandbox.OWNER_LABEL}={owner}"
    return container_sandbox.ask_docker(
        shutil.which("docker"), dict(os.environ), "ps", "--all", "--quiet", "--filter", label
    )


def send(client: TestClient, storage: Path, content: Path) -> str:
    job_id, video_id = uuid4(), uuid4()
    key = f"videos/{video_id}.mp4"
    shutil.copy(content, storage / key)
    request = {"jobId": str(job_id), "videoId": str(video_id), "storageKey": key}
    assert client.post("/v1/index-jobs", json=request).status_code == 202
    return f"/v1/index-jobs/{job_id}"


def test_videos_are_processed_in_containers_and_none_is_left(
    migrated_database: IsolatedDatabase, storage: Path, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    good, damaged = make_silent_video(tmp_path / "good.mp4"), tmp_path / "damaged.mp4"
    damaged.write_bytes(good.read_bytes()[:1000])
    settings = migrated_database.ai_settings(
        worker_enabled=True, worker_idle_seconds=0.05, video_storage_dir=storage, evidence_dir=tmp_path / "evidence"
    )
    # If anything still looked for the programs of this computer, it would not find them.
    (tmp_path / "bin").mkdir()
    (tmp_path / "bin" / "docker").symlink_to(shutil.which("docker"))
    monkeypatch.setenv("PATH", f"{tmp_path / 'bin'}:/bin")

    with TestClient(create_app(settings), base_url=THIS_COMPUTER) as client:
        addresses = [send(client, storage, video) for video in (good, damaged, good)]
        wait_until(lambda: has_ended(client, addresses[-1]))
        answers = [client.get(address).json() for address in addresses]
        thumbnail = client.get(f"{addresses[0]}/thumbnail")

    assert [answer["status"] for answer in answers] == ["SUCCEEDED", "FAILED", "SUCCEEDED"]
    assert (answers[0]["durationMs"], answers[1]["error"]) == (2000, DAMAGED)
    assert (thumbnail.status_code, thumbnail.headers["content-type"]) == (200, "image/jpeg")
    assert containers_of(create_single_worker_lock(settings).owner) == ""


def test_the_start_removes_what_a_killed_service_has_left(
    migrated_database: IsolatedDatabase, storage: Path, tmp_path: Path
) -> None:
    settings = migrated_database.ai_settings(
        worker_enabled=True, video_storage_dir=storage, evidence_dir=tmp_path / "evidence"
    )
    owner = create_single_worker_lock(settings).owner
    left_behind = ("--label", f"{container_sandbox.OWNER_LABEL}={owner}", settings.decoder_image, "600", "sleep", "600")
    container_sandbox.ask_docker(shutil.which("docker"), dict(os.environ), "run", "--detach", *left_behind)
    assert containers_of(owner) != ""

    with TestClient(create_app(settings), base_url=THIS_COMPUTER):
        assert containers_of(owner) == ""


def test_a_docker_that_comes_back_does_not_cost_the_video(
    migrated_database: IsolatedDatabase,
    storage: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    """Docker is away for longer than a job has attempts, for example during an update."""
    settings = migrated_database.ai_settings(
        worker_enabled=True,
        worker_idle_seconds=0.05,
        worker_retry_delay_seconds=0.2,
        worker_max_attempts=2,
        video_storage_dir=storage,
        evidence_dir=tmp_path / "evidence",
    )
    real_ask_docker = container_sandbox.ask_docker
    is_away = Event()
    caplog.set_level("INFO")

    def ask_docker_if_it_is_there(*arguments: object) -> str:
        if is_away.is_set():
            raise DecoderUnavailableError
        return real_ask_docker(*arguments)

    monkeypatch.setattr(container_sandbox, "ask_docker", ask_docker_if_it_is_there)
    with TestClient(create_app(settings), base_url=THIS_COMPUTER) as client:
        is_away.set()
        address = send(client, storage, make_silent_video(tmp_path / "good.mp4"))
        wait_until(lambda: caplog.text.count(f"ended early: {DecoderUnavailableError.__name__}") >= 5)
        is_away.clear()
        wait_until(lambda: has_ended(client, address))

        assert client.get(address).json()["status"] == "SUCCEEDED"


def docker_that_misses_the_end(folder: Path, result: str, times: int) -> Path:
    """Its "start" does not return although the container has ended, and hands over only a part of the output.

    Only for commands whose result is "stdout" or "files" (infra/decoder/run-decoder), and only so many times.
    """
    docker = shutil.which("docker")
    folder.mkdir()
    (folder / "chosen").touch()
    (folder / "hung").touch()
    program = folder / "docker"
    program.write_text(
        f"""#!/bin/sh
cd '{folder}'
if [ "$1" = create ]; then
    container=$({docker} "$@") || exit
    case "$*" in *"/run-decoder {result} "*) echo "$container" >> chosen ;; esac
    echo "$container"
elif [ "$1" = start ] && grep -q "$3" chosen && [ "$(wc -l < hung)" -lt {times} ]; then
    echo "$3" >> hung
    {docker} "$@" > output
    head -c 2000 output
    exec sleep 600
else
    exec {docker} "$@"
fi
"""
    )
    program.chmod(0o755)
    return folder


def pictures_in(evidence: Path) -> dict[str, bytes]:
    return {file.name: file.read_bytes() for file in evidence.rglob("*.jpg")}


def test_a_lost_container_costs_one_attempt_and_leaves_no_half_result(
    migrated_database: IsolatedDatabase,
    storage: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    """Docker misses the end of the container that makes the pictures, when a part of them has arrived."""
    video = make_silent_video(tmp_path / "good.mp4")
    caplog.set_level("INFO")
    pictures = []
    for times in (0, 1):
        evidence = tmp_path / f"evidence-{times}"
        settings = migrated_database.ai_settings(
            worker_enabled=True,
            worker_idle_seconds=0.05,
            worker_retry_delay_seconds=0.2,
            worker_max_attempts=2,
            evidence_part_timeout_seconds=10,
            video_storage_dir=storage,
            evidence_dir=evidence,
        )
        folder = docker_that_misses_the_end(tmp_path / f"docker-{times}", "files", times)
        with monkeypatch.context() as patch:
            patch.setenv("PATH", f"{folder}:{os.environ['PATH']}")
            with TestClient(create_app(settings), base_url=THIS_COMPUTER) as client:
                address = send(client, storage, video)
                wait_until(lambda client=client, address=address: has_ended(client, address))
                assert client.get(address).json()["status"] == "SUCCEEDED"
        pictures.append(pictures_in(evidence))

    assert caplog.text.count(f"ended early: {DecoderCrashedError.__name__}") == 1
    undisturbed, after_the_loss = pictures
    assert len(undisturbed) > 0
    assert after_the_loss == undisturbed
    assert containers_of(create_single_worker_lock(settings).owner) == ""


def test_a_container_that_is_lost_in_every_attempt_ends_the_job_without_blaming_the_video(
    migrated_database: IsolatedDatabase,
    storage: Path,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    attempts = 2
    settings = migrated_database.ai_settings(
        worker_enabled=True,
        worker_idle_seconds=0.05,
        worker_retry_delay_seconds=0.2,
        worker_max_attempts=attempts,
        ffprobe_timeout_seconds=5,
        video_storage_dir=storage,
        evidence_dir=tmp_path / "evidence",
    )
    folder = docker_that_misses_the_end(tmp_path / "docker", "stdout", times=100)
    monkeypatch.setenv("PATH", f"{folder}:{os.environ['PATH']}")
    caplog.set_level("INFO")

    with TestClient(create_app(settings), base_url=THIS_COMPUTER) as client:
        address = send(client, storage, make_silent_video(tmp_path / "good.mp4"))
        wait_until(lambda: has_ended(client, address))
        answer = client.get(address).json()

    assert (answer["status"], answer["error"]) == ("FAILED", DECODER_CRASHED)
    assert caplog.text.count(f"ended early: {DecoderCrashedError.__name__}") == attempts
    # One container for each attempt, and nothing tried in between.
    assert len((folder / "hung").read_text().split()) == attempts
    assert containers_of(create_single_worker_lock(settings).owner) == ""
