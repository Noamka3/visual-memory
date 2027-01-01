"""End-to-end: no crash leaves a file without a video, and no recovery takes the file of a video.

The packaged backend is killed (SIGKILL) at exact moments, or loses its database, its storage directory or
the answer to a commit, and is started again (ARCHITECTURE §10.5).

Run with ``uv run pytest -m e2e`` after building the backend jar (see docs/TESTING.md).
"""

import os
import shutil
import threading
import time
from collections.abc import Callable, Iterator
from contextlib import AbstractContextManager, contextmanager
from dataclasses import dataclass, field, replace
from pathlib import Path
from uuid import uuid4

import pytest
from sqlalchemy import Connection, Engine, create_engine, text

from tests.conftest import unused_local_port
from tests.e2e.conftest import (
    BACKEND_STARTUP_SECONDS,
    STOP_SECONDS,
    RunningService,
    launched_backend,
    log_events,
    wait_until_up,
)
from tests.e2e.video_api import MP4_HEADER, fetch, multipart, upload
from tests.integration.conftest import DATABASE_NAME, IsolatedDatabase, started_database
from tests.integration.stalling_proxy import stalling_proxy

pytestmark = pytest.mark.e2e

WAIT_SECONDS = 60
CONTENT = MP4_HEADER + bytes(300_000)
UPLOAD = multipart("Lecture", "lecture.mp4", "video/mp4", CONTENT)


@dataclass
class Installation:
    """A database and its storage directory, and the backends that use them one after the other."""

    database: IsolatedDatabase
    admin: Engine
    directory: Path
    storage: Path = field(init=False)

    def __post_init__(self) -> None:
        self.storage = self.directory / "storage"

    def launched(self, database: IsolatedDatabase | None = None) -> AbstractContextManager[RunningService]:
        """A backend that is only just starting."""
        logs = self.directory / f"run-{uuid4().hex}"
        logs.mkdir()
        log = logs / "backend.log"
        return launched_backend(database or self.database, unused_local_port(), self.storage, log)

    @contextmanager
    def backend(self, database: IsolatedDatabase | None = None) -> Iterator[RunningService]:
        """A backend that has started, so its recovery is over."""
        with self.launched(database) as service:
            wait_until_started(service)
            yield service

    def refusal(self, database: IsolatedDatabase | None = None) -> str:
        """The log of a backend that does not start."""
        with self.launched(database) as service:
            assert service.process.wait(BACKEND_STARTUP_SECONDS) == 1
            return service.log()

    def sql(self, statement: str) -> None:
        with self.admin.begin() as connection:
            connection.execute(text(statement))

    def values(self, query: str) -> list[str]:
        with self.admin.connect() as connection:
            return sorted(str(value) for value in connection.execute(text(query)).scalars())

    def notes(self) -> list[str]:
        return self.values("SELECT state FROM core.unattached_files")

    def stored_files(self) -> list[str]:
        return sorted(f"videos/{file.name}" for file in (self.storage / "videos").iterdir())

    def assert_complete(self, *video_ids: str) -> None:
        """Exactly these videos exist, each with its file, and nothing else is on the disk or noted."""
        expected = sorted(f"videos/{video_id}.mp4" for video_id in video_ids)
        assert self.values("SELECT storage_key FROM core.videos") == expected
        assert self.stored_files() == expected
        assert all((self.storage / key).read_bytes() == CONTENT for key in expected)
        assert self.notes() == []
        assert list((self.storage / ".incoming").iterdir()) == []


@pytest.fixture(scope="module")
def database() -> Iterator[IsolatedDatabase]:
    """Not the shared one: these tests slow down and block its tables."""
    with started_database() as started:
        yield started


@pytest.fixture
def installation(database: IsolatedDatabase, tmp_path: Path) -> Iterator[Installation]:
    engine = create_engine(database.admin_url())
    yield Installation(database, engine, tmp_path)
    with engine.begin() as connection:
        connection.execute(text("DROP SCHEMA core CASCADE"))
        connection.execute(text("CREATE SCHEMA core AUTHORIZATION backend_app"))
    engine.dispose()


def wait_until_started(service: RunningService) -> None:
    wait_until_up(f"{service.base_url}/actuator/health/liveness", BACKEND_STARTUP_SECONDS, service.process)


def store_video(service: RunningService) -> str:
    status, _, body = upload(service.base_url, UPLOAD)
    assert status == 201
    return str(body["videoId"])


def delete_video(service: RunningService, video_id: str) -> int:
    return fetch(service.base_url, f"/api/v1/videos/{video_id}", "DELETE")[0]


def in_background(action: Callable[[], object]) -> threading.Thread:
    """For a request whose answer never comes, because the backend is killed."""

    def run() -> None:
        with pytest.raises(OSError):
            action()

    thread = threading.Thread(target=run)
    thread.start()
    return thread


def wait_until(condition: Callable[[], bool]) -> None:
    deadline = time.monotonic() + WAIT_SECONDS
    while not condition():
        if time.monotonic() > deadline:
            pytest.fail("this never happened")
        time.sleep(0.005)


def kill(service: RunningService) -> None:
    service.process.kill()
    service.process.wait(STOP_SECONDS)


class CommitGate:
    """Holds up the COMMIT of every transaction that adds or deletes a video, until it is opened."""

    def __init__(self, installation: Installation, connection: Connection) -> None:
        self._installation = installation
        self._connection = connection

    def is_reached(self) -> bool:
        return self._sessions_waiting_for("wait_event = 'advisory'")

    def holds_up_the_next_start(self) -> bool:
        """The new backend waits for a row or a table that the held transaction has changed."""
        return self._sessions_waiting_for("wait_event <> 'advisory'")

    def open(self) -> None:
        self._connection.execute(text("SELECT pg_advisory_unlock(1)"))

    def _sessions_waiting_for(self, condition: str) -> bool:
        query = f"SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND {condition}"
        return self._installation.values(query) != []


@contextmanager
def held_up_commits(installation: Installation, event: str) -> Iterator[CommitGate]:
    """From now on, PostgreSQL stops inside the COMMIT after an INSERT or a DELETE of a video.

    With a lock and not with a waiting time, so that nothing depends on the speed of the computer.
    """
    installation.sql(
        "CREATE FUNCTION core.wait_in_commit() RETURNS trigger LANGUAGE plpgsql"
        " AS 'BEGIN PERFORM pg_advisory_xact_lock(1); RETURN NULL; END'"
    )
    installation.sql(
        f"CREATE CONSTRAINT TRIGGER held_up_commit AFTER {event} ON core.videos"
        " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION core.wait_in_commit()"
    )
    with installation.admin.connect() as connection:
        connection.execute(text("SELECT pg_advisory_lock(1)"))
        yield CommitGate(installation, connection)


def messages_of(log: str) -> list[str]:
    return [event.message for event in log_events(log)]


def test_a_crash_before_the_commit_of_an_upload_leaves_nothing(installation: Installation) -> None:
    with installation.backend() as backend, installation.admin.connect() as blocker:
        kept = store_video(backend)
        blocker.execute(text("LOCK TABLE core.videos IN EXCLUSIVE MODE"))
        client = in_background(lambda: upload(backend.base_url, UPLOAD))
        wait_until(lambda: len(installation.stored_files()) == 2)
        kill(backend)
        client.join(WAIT_SECONDS)
        blocker.rollback()
    assert len(installation.stored_files()) == 2

    with installation.backend():
        installation.assert_complete(kept)


@pytest.mark.parametrize("ends", ["during the next start", "after the next start"])
def test_an_upload_whose_commit_ends_after_the_crash_keeps_its_file(installation: Installation, ends: str) -> None:
    """PostgreSQL finishes a commit also without the backend that sent it."""
    with installation.backend() as backend, held_up_commits(installation, "INSERT") as gate:
        client = in_background(lambda: upload(backend.base_url, UPLOAD))
        wait_until(gate.is_reached)
        kill(backend)
        client.join(WAIT_SECONDS)

        with installation.launched() as next_backend:
            if ends == "during the next start":
                wait_until(gate.holds_up_the_next_start)
                gate.open()
            wait_until_started(next_backend)
            if ends == "after the next start":
                assert installation.values("SELECT id FROM core.videos") == []
                gate.open()

            wait_until(lambda: installation.values("SELECT id FROM core.videos") != [])
            [video_id] = installation.values("SELECT id FROM core.videos")
            installation.assert_complete(video_id)
            status, _, content = fetch(next_backend.base_url, f"/api/v1/videos/{video_id}/content")
            assert (status, content == CONTENT) == (200, True)
            has_given_up_waiting = any("It is not known yet" in m for m in messages_of(next_backend.log()))
            assert has_given_up_waiting == (ends == "after the next start")


@pytest.mark.parametrize("ends", ["before the next start", "during the next start"])
def test_a_crash_during_the_commit_of_a_deletion_deletes_the_file_too(installation: Installation, ends: str) -> None:
    with installation.backend() as backend, held_up_commits(installation, "DELETE") as gate:
        kept, deleted = store_video(backend), store_video(backend)
        client = in_background(lambda: delete_video(backend, deleted))
        wait_until(gate.is_reached)
        kill(backend)
        client.join(WAIT_SECONDS)
        if ends == "before the next start":
            gate.open()
            wait_until(lambda: installation.notes() == ["TO_DELETE"])
        assert len(installation.stored_files()) == 2

        with installation.launched() as next_backend:
            if ends == "during the next start":
                # The start waits for the commit, because otherwise it would not see the note yet.
                wait_until(gate.holds_up_the_next_start)
                gate.open()
            wait_until_started(next_backend)
            installation.assert_complete(kept)


@pytest.mark.parametrize("event", ["INSERT", "DELETE"])
def test_a_lost_answer_to_a_commit_that_succeeded_is_repaired(installation: Installation, event: str) -> None:
    own = installation.database
    answers: list[int] = []
    with (
        stalling_proxy(own.host, own.port, stall_queries=False) as proxy,
        installation.backend(replace(own, host="127.0.0.1", port=proxy.port)) as backend,
    ):
        video_id = store_video(backend)
        requests = {
            "INSERT": lambda: upload(backend.base_url, UPLOAD)[0],
            "DELETE": lambda: delete_video(backend, video_id),
        }
        with held_up_commits(installation, event) as gate:
            client = threading.Thread(target=lambda: answers.append(requests[event]()))
            client.start()
            wait_until(gate.is_reached)
            proxy.disconnect()
            client.join(WAIT_SECONDS)
            gate.open()
        expected_videos = 2 if event == "INSERT" else 0
        wait_until(lambda: len(installation.values("SELECT id FROM core.videos")) == expected_videos)
        messages = messages_of(backend.log())

    assert answers[0] >= 500
    video_ids = installation.values("SELECT id FROM core.videos")
    if event == "DELETE":
        assert any(video_id in message for message in messages)
    with installation.backend():
        installation.assert_complete(*video_ids)


def test_an_upload_whose_commit_fails_leaves_nothing_after_the_next_start(installation: Installation) -> None:
    with installation.backend() as backend:
        kept = store_video(backend)
        installation.sql(
            "CREATE FUNCTION core.refuse() RETURNS trigger LANGUAGE plpgsql"
            " AS 'BEGIN RAISE EXCEPTION ''refused by the test''; END'"
        )
        installation.sql(
            "CREATE CONSTRAINT TRIGGER refuse_commit AFTER INSERT ON core.videos"
            " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION core.refuse()"
        )
        status, _, body = upload(backend.base_url, UPLOAD)
        assert (status, body["code"]) == (500, "UPLOAD_OUTCOME_UNKNOWN")
    # The backend cannot know that nothing was saved, so it kept the file.
    assert installation.notes() == ["UPLOADING"]
    assert len(installation.stored_files()) == 2

    with installation.backend():
        installation.assert_complete(kept)


@pytest.mark.skipif(os.geteuid() == 0, reason="root ignores file permissions")
def test_a_file_that_cannot_be_deleted_is_tried_again_at_every_start(installation: Installation) -> None:
    videos = installation.storage / "videos"
    with installation.backend() as backend:
        kept, deleted = store_video(backend), store_video(backend)
        videos.chmod(0o500)
        assert delete_video(backend, deleted) == 204
        assert fetch(backend.base_url, f"/api/v1/videos/{deleted}")[0] == 404
        kill(backend)
    videos.chmod(0o700)
    # A directory under the key of the file: the backend starts, but it cannot delete this either.
    file = videos / f"{deleted}.mp4"
    file.unlink()
    (file / "content").mkdir(parents=True)

    for _ in range(2):
        with installation.backend() as backend:
            assert installation.notes() == ["TO_DELETE"]
            assert any(f"videos/{deleted}.mp4 could not be deleted yet" in m for m in messages_of(backend.log()))
            assert store_video(backend) != kept

    shutil.rmtree(file)
    file.write_bytes(CONTENT)
    with installation.backend():
        assert installation.notes() == []
        assert not file.exists()
        assert (videos / f"{kept}.mp4").exists()


def test_a_disconnected_storage_keeps_the_note_until_it_is_back(installation: Installation) -> None:
    disconnected = installation.directory / "disconnected"
    with installation.backend() as backend:
        kept, deleted = store_video(backend), store_video(backend)
        installation.storage.rename(disconnected)
        assert delete_video(backend, deleted) == 204
        assert upload(backend.base_url, UPLOAD)[0] >= 500
        kill(backend)
    notes = installation.notes()
    assert "TO_DELETE" in notes

    # Now only the empty directory under the missing disk. The refused upload may have made it already:
    # Tomcat creates its directory for temporary files again.
    installation.storage.mkdir(exist_ok=True)
    assert "has no file '.storage-id'" in installation.refusal()
    assert installation.notes() == notes

    shutil.rmtree(installation.storage)
    disconnected.rename(installation.storage)
    with installation.backend():
        installation.assert_complete(kept)


def test_the_storage_of_another_database_is_refused_and_not_changed(installation: Installation) -> None:
    with installation.backend() as backend:
        kept = store_video(backend)
    own = installation.storage
    foreign = installation.directory / "foreign"
    shutil.copytree(own, foreign)
    (foreign / ".storage-id").write_text(str(uuid4()))
    installation.sql(
        "INSERT INTO core.unattached_files (storage_key, storage_id, state)"
        f" SELECT 'videos/{uuid4()}.mp4', id, 'TO_DELETE' FROM core.video_storage"
    )

    installation.storage = foreign
    log = installation.refusal()

    assert "is the storage directory of another database" in log
    assert installation.stored_files() == [f"videos/{kept}.mp4"]
    assert installation.notes() == ["TO_DELETE"]
    installation.storage = own
    with installation.backend():
        installation.assert_complete(kept)


def test_without_a_database_nothing_is_deleted(installation: Installation) -> None:
    with installation.backend() as backend:
        store_video(backend)
        store_video(backend)
        kill(backend)
    before = installation.stored_files()
    assert len(before) == 2

    installation.refusal(replace(installation.database, port=unused_local_port()))

    assert installation.stored_files() == before


def test_a_recovery_that_is_killed_again_and_again_reaches_the_end(installation: Installation) -> None:
    interrupted = 1_500
    with installation.backend() as backend:
        kept = store_video(backend)
    keys = [f"videos/{uuid4()}.mp4" for _ in range(interrupted)]
    for key in keys:
        (installation.storage / key).write_bytes(b"left behind")
    with installation.admin.begin() as connection:
        connection.execute(
            text(
                "INSERT INTO core.unattached_files (storage_key, storage_id, state)"
                " SELECT :key, id, :state FROM core.video_storage"
            ),
            [{"key": key, "state": ("UPLOADING", "TO_DELETE")[number % 2]} for number, key in enumerate(keys)],
        )

    for already_done in (1, 400, 800):
        with installation.launched() as backend:
            wait_until(lambda done=already_done: len(installation.notes()) <= interrupted - done)
            kill(backend)
        # The recovery was stopped in the middle, and no file went without its note.
        left = installation.values("SELECT storage_key FROM core.unattached_files")
        assert 0 < len(left) < interrupted
        assert set(installation.stored_files()) - {f"videos/{kept}.mp4"} <= set(left)

    with installation.backend():
        installation.assert_complete(kept)


def test_a_deletion_removes_a_second_name_of_the_file(installation: Installation) -> None:
    with installation.backend() as backend:
        deleted = store_video(backend)
        second_name = installation.storage / ".incoming" / f"{uuid4()}.part"
        os.link(installation.storage / "videos" / f"{deleted}.mp4", second_name)
        assert delete_video(backend, deleted) == 204
        installation.assert_complete()


def undo_the_migration(installation: Installation) -> None:
    """The state of an installation before V6: no notes, and no identifier."""
    installation.sql("DROP TABLE core.unattached_files, core.video_storage")
    installation.sql("DELETE FROM core.flyway_schema_history WHERE version = '6'")
    (installation.storage / ".storage-id").unlink()


def test_an_update_keeps_the_existing_videos(installation: Installation) -> None:
    with installation.backend() as backend:
        first, second = store_video(backend), store_video(backend)
    undo_the_migration(installation)

    with installation.backend() as backend:
        installation.assert_complete(first, second)
        assert delete_video(backend, first) == 204
        installation.assert_complete(second)


def test_an_update_with_the_wrong_directory_is_refused(installation: Installation) -> None:
    with installation.backend() as backend:
        kept = store_video(backend)
    undo_the_migration(installation)
    own = installation.storage

    installation.storage = installation.directory / "wrong"
    assert "holds none of the videos of this database" in installation.refusal()
    assert not (installation.storage / ".storage-id").exists()

    installation.storage = own
    with installation.backend():
        installation.assert_complete(kept)


def run_in(database: IsolatedDatabase, command: str) -> None:
    result = database.container.exec(["sh", "-c", command])
    assert result.exit_code == 0


def test_a_backup_of_both_parts_is_restored_completely(installation: Installation, tmp_path: Path) -> None:
    """The steps of ARCHITECTURE §10.5, into a new database and a new directory."""
    with installation.backend() as backend:
        kept = store_video(backend)
    unfinished = f"videos/{uuid4()}.mp4"
    (installation.storage / unfinished).write_bytes(b"left behind")
    installation.sql(
        "INSERT INTO core.unattached_files (storage_key, storage_id, state)"
        f" SELECT '{unfinished}', id, 'UPLOADING' FROM core.video_storage"
    )

    source = installation.database
    dump = "/tmp/backup.dump"  # inside the container
    run_in(source, f"pg_dump -Fc -n core -U {source.admin_user} -f {dump} {DATABASE_NAME}")
    copy_of_the_files = tmp_path / "backup"
    shutil.copytree(installation.storage, copy_of_the_files)
    [archive, _] = source.container.get_wrapped_container().get_archive(dump)
    content = b"".join(archive)

    with started_database() as target:
        assert target.container.get_wrapped_container().put_archive("/tmp", content)
        options = f"--clean --if-exists --exit-on-error -U {target.admin_user} -d {DATABASE_NAME}"
        run_in(target, f"pg_restore {options} {dump}")
        directory = tmp_path / "restored"
        directory.mkdir()
        engine = create_engine(target.admin_url())
        restored = Installation(target, engine, directory)
        copy_of_the_files.rename(restored.storage)

        with restored.backend() as backend:
            restored.assert_complete(kept)
            new = store_video(backend)
            assert delete_video(backend, kept) == 204
            restored.assert_complete(new)
        engine.dispose()
    # The original is as it was.
    assert installation.stored_files() == sorted([f"videos/{kept}.mp4", unfinished])
    assert installation.notes() == ["UPLOADING"]
