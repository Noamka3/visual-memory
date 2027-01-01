"""The worker is really killed (SIGKILL), or PostgreSQL is, and a new process has to finish the job.

Afterwards the results must be those of a video that was analysed without an interruption. How often each
model was asked is counted too: a batch is saved once, but after a crash it can be calculated twice.
"""

import os
import shutil
import signal
import subprocess
import sys
from collections import Counter
from collections.abc import Iterator
from pathlib import Path

import pytest
from alembic import command
from sqlalchemy import func, select, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from app.db.engine import create_application_engine, create_db_engine
from app.db.migrations import MIGRATION_SEARCH_PATH
from app.db.models import IndexAnalysisRow, JobIndexRow, SearchIndexRow, SegmentRow
from app.indexing.analysis_results import EVIDENCE_KINDS, AnalysisKind
from app.indexing.search_index import IndexOutcome, SegmentSettings
from app.jobs.index_job import INTERRUPTED_TOO_OFTEN, IndexJob, JobStatus
from app.jobs.worker import IndexJobWorker
from app.repositories.search_index_repository import SearchIndexRepository
from tests.fakes.models import FakeTextDetector, FakeTextEncoder
from tests.integration.conftest import DATABASE_NAME, SERVICE_ROOT, IsolatedDatabase, alembic_config, started_database
from tests.integration.crashing_worker import (
    AFTER_AN_ANALYSIS,
    AFTER_BUILDING,
    AFTER_COMMIT,
    AFTER_THE_END,
    BEFORE_BUILDING,
    BEFORE_COMMIT,
    NOWHERE,
    TEXT_MODEL,
    WHILE_BUILDING,
    WHILE_PUBLISHING,
)
from tests.integration.test_analysis import (
    SPEECH,
    TEXT,
    VECTORS,
    Service,
    assert_complete,
    calls,
    silent_video,  # noqa: F401 - a fixture that video needs
    video,  # noqa: F401 - a fixture
)
from tests.integration.worker_helpers import stored, wait_until

pytestmark = pytest.mark.integration

BATCHES = {SPEECH: 3, TEXT: 3, VECTORS: 3}
# One for the words that all segments have in common, and one for the pictures of each segment.
TEXT_VECTOR_BATCHES = 4
KILLED = -signal.SIGKILL


class WorkerProcess:
    def __init__(self, database: IsolatedDatabase, directory: Path) -> None:
        self._directory = directory
        self._environment = {
            "PATH": os.environ["PATH"],
            "DB_HOST": database.host,
            "DB_PORT": str(database.port),
            "DB_NAME": DATABASE_NAME,
            "AI_DB_PASSWORD": database.ai_password,
        }

    def start(self, place: str = NOWHERE, number: int = 1, ffmpeg: str = "ffmpeg") -> subprocess.Popen:
        command = [sys.executable, "-m", "tests.integration.crashing_worker", str(self._directory), ffmpeg, place]
        return subprocess.Popen([*command, str(number)], cwd=SERVICE_ROOT, env=self._environment)

    def run(self, place: str = NOWHERE, number: int = 1) -> int:
        """Until no job is waiting, or until the process is killed. Returns the exit code."""
        return self.start(place, number).wait(timeout=60)

    def model_calls(self) -> dict[AnalysisKind, int]:
        counted = Counter((self._directory / "model-calls.txt").read_text().splitlines())
        return {kind: counted[kind] for kind in EVIDENCE_KINDS}

    def text_model_calls(self) -> int:
        return (self._directory / "model-calls.txt").read_text().splitlines().count(TEXT_MODEL)


@pytest.fixture
def service(sessions: sessionmaker[Session], tmp_path: Path) -> Service:
    return Service(sessions, tmp_path)


@pytest.fixture
def worker(migrated_database: IsolatedDatabase, tmp_path: Path) -> WorkerProcess:
    return WorkerProcess(migrated_database, tmp_path)


def assert_the_same_as_without_a_crash(service: Service, job: IndexJob, video: Path) -> None:  # noqa: F811
    assert_complete(service, job)
    undisturbed = service.add(video)
    service.attempt()
    for kind in EVIDENCE_KINDS:
        assert service.results.evidence(job.id, kind) == service.results.evidence(undisturbed.id, kind)
        [only_run] = service.results.runs_of_video(job.video_id, kind)
        assert only_run.batches_done == only_run.batch_count == BATCHES[kind]
    assert_one_active_index(service, job)
    assert service.segments(job) == service.segments(undisturbed)


def assert_one_active_index(service: Service, job: IndexJob) -> None:
    with service.sessions() as session:
        [only_index] = session.scalars(select(SearchIndexRow.id).where(SearchIndexRow.video_id == job.video_id))
    assert service.index_outcome(job) == IndexOutcome.PUBLISHED
    assert service.active_index(job) == (only_index, job.id)
    assert len(service.segments(job)) == 3


@pytest.mark.parametrize(
    ("place", "number", "calculated_again"),
    [
        pytest.param(SPEECH, 2, SPEECH, id="while the second speech batch is calculated"),
        pytest.param(TEXT, 1, TEXT, id="while the first text batch is calculated"),
        pytest.param(VECTORS, 3, VECTORS, id="while the last vector batch is calculated"),
        pytest.param(BEFORE_COMMIT, 2, SPEECH, id="before the commit of a speech batch"),
        pytest.param(BEFORE_COMMIT, 5, TEXT, id="before the commit of a text batch"),
        pytest.param(BEFORE_COMMIT, 9, VECTORS, id="before the last commit"),
        pytest.param(AFTER_COMMIT, 2, None, id="after the commit of a speech batch"),
        pytest.param(AFTER_COMMIT, 9, None, id="after the last commit"),
        pytest.param(AFTER_AN_ANALYSIS, 1, None, id="between two analyses"),
        pytest.param(AFTER_AN_ANALYSIS, 3, None, id="before the job is marked as finished"),
    ],
)
def test_a_killed_worker_loses_at_most_the_batch_it_was_working_on(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
    place: str,
    number: int,
    calculated_again: AnalysisKind | None,
) -> None:
    job = service.add(video)

    assert worker.run(place, number) == KILLED
    assert stored(service.sessions, job).status == JobStatus.RUNNING, "nobody could tidy up"
    assert worker.run() == 0

    repeated = {kind: 1 if kind == calculated_again else 0 for kind in EVIDENCE_KINDS}
    assert worker.model_calls() == {kind: BATCHES[kind] + repeated[kind] for kind in EVIDENCE_KINDS}
    assert stored(service.sessions, job).attempts == 2
    assert_the_same_as_without_a_crash(service, job, video)


@pytest.mark.parametrize(
    ("place", "is_built"),
    [(BEFORE_BUILDING, False), (WHILE_BUILDING, False), (AFTER_BUILDING, True), (WHILE_PUBLISHING, True)],
)
def test_a_worker_that_is_killed_around_the_index_leaves_all_of_it_or_nothing(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
    place: str,
    is_built: bool,
) -> None:
    job = service.add(video)

    assert worker.run(place) == KILLED

    rows = {SearchIndexRow: 1, IndexAnalysisRow: 5, SegmentRow: 3, JobIndexRow: 1}
    assert {table: count(service, table) for table in rows} == (rows if is_built else dict.fromkeys(rows, 0))
    assert service.active_index(job) is None, "not active before the job has succeeded"
    assert stored(service.sessions, job).status == JobStatus.RUNNING

    assert worker.run() == 0
    assert worker.model_calls() == BATCHES, "no model was asked again"
    assert_the_same_as_without_a_crash(service, job, video)


def count(service: Service, table: type) -> int:
    with service.sessions() as session:
        return session.scalar(select(func.count()).select_from(table))


def test_a_worker_that_is_killed_right_after_the_end_has_finished_the_job(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
) -> None:
    job = service.add(video)

    # The first call comes before any job, and the second one ends this job.
    assert worker.run(AFTER_THE_END, 2) == KILLED

    assert_one_active_index(service, job)
    assert (stored(service.sessions, job).status, stored(service.sessions, job).attempts) == (JobStatus.SUCCEEDED, 1)
    assert worker.run() == 0
    assert_one_active_index(service, job)


@pytest.mark.parametrize("place", [WHILE_BUILDING, AFTER_BUILDING, WHILE_PUBLISHING])
def test_the_earlier_index_stays_active_while_a_new_one_is_interrupted(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
    place: str,
) -> None:
    service.pretend_that_the_models_are_real()
    # Other segments than those of the worker process, so the second job needs an index of its own.
    service.segment_settings = SegmentSettings(5000, 0)
    first = service.add(video)
    service.attempt()
    before, segments_before = service.active_index(first), service.segments(first)
    second = service.add(video, first.video_id)

    assert worker.run(place) == KILLED
    assert (service.active_index(first), service.segments(first)) == (before, segments_before)

    assert worker.run() == 0
    assert service.active_index(first)[1] == second.id
    assert service.segments(first) == segments_before, "the way back exists"


@pytest.mark.parametrize(
    ("place", "number", "repeated_calls"),
    [
        pytest.param(AFTER_AN_ANALYSIS, 3, 0, id="between the evidence and the vectors of text"),
        pytest.param(TEXT_MODEL, 1, 1, id="while the first text is encoded"),
        pytest.param(TEXT_MODEL, 3, 1, id="while a written text is encoded"),
        pytest.param(BEFORE_COMMIT, 11, 1, id="before the commit of a batch of vectors"),
        pytest.param(AFTER_COMMIT, 11, 0, id="after the commit of a batch of vectors"),
        pytest.param(AFTER_AN_ANALYSIS, 4, 0, id="between the vectors of speech and of written text"),
        pytest.param(AFTER_AN_ANALYSIS, 5, 0, id="between the last vector and the index"),
    ],
)
def test_a_worker_that_is_killed_while_text_is_encoded_loses_at_most_one_batch(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
    place: str,
    number: int,
    repeated_calls: int,
) -> None:
    job = service.add(video)

    assert worker.run(place, number) == KILLED
    assert count(service, SearchIndexRow) == 0
    assert worker.run() == 0

    assert worker.model_calls() == BATCHES, "the evidence was not analysed again"
    assert worker.text_model_calls() == TEXT_VECTOR_BATCHES + repeated_calls
    assert_the_same_as_without_a_crash(service, job, video)


def test_a_job_that_gets_further_survives_more_crashes_than_attempts_without_progress(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
) -> None:
    job = service.add(video)

    crashes = 0
    while worker.run(AFTER_COMMIT, 1) == KILLED:
        crashes += 1

    assert crashes == sum(BATCHES.values()) + TEXT_VECTOR_BATCHES
    assert stored(service.sessions, job).attempts == crashes + 1
    assert worker.model_calls() == BATCHES
    assert_the_same_as_without_a_crash(service, job, video)


def test_a_job_that_always_crashes_at_the_same_place_fails_after_three_attempts_without_progress(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
) -> None:
    job = service.add(video)

    exit_codes = [worker.run(TEXT, 1) for _ in range(5)]

    # The first attempt made progress with the speech, and the three after it none.
    failed = stored(service.sessions, job)
    assert exit_codes == [KILLED] * 4 + [0]
    assert (failed.status, failed.error_message) == (JobStatus.FAILED, INTERRUPTED_TOO_OFTEN)
    assert service.results.batches_done(job.id, SPEECH) == BATCHES[SPEECH], "finished results stay"


@pytest.mark.parametrize("output", ["decoded.txt", "%d.jpg"], ids=["sound", "pictures"])
def test_an_ffmpeg_that_outlives_the_worker_does_not_disturb_the_next_one(
    service: Service,
    worker: WorkerProcess,
    video: Path,  # noqa: F811
    tmp_path: Path,
    output: str,
) -> None:
    """The made-up ffmpeg goes on writing rubbish under the names that the real one uses.

    Each run has a directory of its own. In the application it is in a container, and gone with it.
    """
    pid_file = tmp_path / "orphan"
    fake_ffmpeg = tmp_path / "ffmpeg"
    fake_ffmpeg.write_text(f"""#!/bin/sh
is_the_run=
for argument in "$@"; do
    case "$argument" in {output}) is_the_run=yes;; esac
done
[ -n "$is_the_run" ] || exec {shutil.which("ffmpeg")} "$@"
echo $$ > {pid_file}
while :; do
    for name in sound.wav packets.txt decoded.txt 0.jpg 1000.jpg 3000.jpg; do echo bad > "$name"; done
    /bin/sleep 0.01
done 2> /dev/null
""")
    fake_ffmpeg.chmod(0o755)
    job = service.add(video)

    process = worker.start(ffmpeg=str(fake_ffmpeg))
    wait_until(lambda: pid_file.exists() and pid_file.read_text().endswith("\n"))
    process.kill()
    process.wait()
    orphan = int(pid_file.read_text())
    try:
        assert worker.run() == 0
        os.kill(orphan, 0)  # raises if it had ended, and then this would have shown nothing
    finally:
        os.kill(orphan, signal.SIGKILL)

    assert_the_same_as_without_a_crash(service, job, video)


@pytest.fixture
def own_database() -> Iterator[IsolatedDatabase]:
    """The crash also cuts the connections of everybody else, so this test does not share its database."""
    with started_database() as database:
        engine = create_db_engine(database.ai_settings(), search_path=MIGRATION_SEARCH_PATH)
        with engine.begin() as connection:
            command.upgrade(alembic_config(connection), "head")
        engine.dispose()
        yield database


def test_a_crash_of_postgresql_loses_no_saved_batch(
    own_database: IsolatedDatabase,
    video: Path,  # noqa: F811
    tmp_path: Path,
) -> None:
    """If one of its processes is killed, PostgreSQL ends all others and recovers from its log."""
    engine = create_application_engine(own_database.ai_settings())
    service = Service(sessionmaker(engine), tmp_path)
    job = service.add(video)

    def kill_a_server_process(call_number: int) -> None:
        if call_number == 2:
            with engine.connect() as connection:
                pid = connection.scalar(text("SELECT pg_backend_pid()"))
                assert own_database.container.exec(["bash", "-c", f"kill -9 {pid}"]).exit_code == 0

    service.text = FakeTextDetector(before_call=kill_a_server_process)
    service.pretend_that_the_models_are_real()
    analysis = service.analysis()
    worker = IndexJobWorker(service.sessions, service.pipeline(analysis), retry_delay_seconds=0)

    def is_finished() -> bool:
        worker.run_once()
        return status_if_reachable(service, job) == JobStatus.SUCCEEDED

    wait_until(is_finished)

    assert calls(service) == {SPEECH: 3, TEXT: 4, VECTORS: 3}
    assert_the_same_as_without_a_crash(service, job, video)
    engine.dispose()


def test_a_crash_of_postgresql_while_text_is_encoded_loses_no_saved_batch(
    own_database: IsolatedDatabase,
    video: Path,  # noqa: F811
    tmp_path: Path,
) -> None:
    engine = create_application_engine(own_database.ai_settings())
    service = Service(sessionmaker(engine), tmp_path)
    job = service.add(video)

    def kill_a_server_process(call_number: int) -> None:
        if call_number == 3:
            with engine.connect() as connection:
                pid = connection.scalar(text("SELECT pg_backend_pid()"))
                assert own_database.container.exec(["bash", "-c", f"kill -9 {pid}"]).exit_code == 0

    service.text_vectors = FakeTextEncoder(before_call=kill_a_server_process)
    service.pretend_that_the_models_are_real()
    worker = IndexJobWorker(service.sessions, service.pipeline(service.analysis()), retry_delay_seconds=0)

    def is_finished() -> bool:
        worker.run_once()
        return status_if_reachable(service, job) == JobStatus.SUCCEEDED

    wait_until(is_finished)

    assert calls(service) == BATCHES
    assert len(service.text_vectors.calls) == TEXT_VECTOR_BATCHES + 1
    assert_the_same_as_without_a_crash(service, job, video)
    engine.dispose()


def test_a_crash_of_postgresql_while_the_index_is_built_leaves_no_part_of_it(
    own_database: IsolatedDatabase,
    video: Path,  # noqa: F811
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    engine = create_application_engine(own_database.ai_settings())
    service = Service(sessionmaker(engine), tmp_path)
    service.pretend_that_the_models_are_real()
    job = service.add(video)
    add_segments = SearchIndexRepository.add_segments
    crashes = []

    def kill_postgresql_once(repository: SearchIndexRepository, *arguments: object) -> None:
        add_segments(repository, *arguments)
        if not crashes:
            pid = repository._session.scalar(text("SELECT pg_backend_pid()"))
            crashes.append(own_database.container.exec(["bash", "-c", f"kill -9 {pid}"]).exit_code)

    monkeypatch.setattr(SearchIndexRepository, "add_segments", kill_postgresql_once)
    worker = IndexJobWorker(service.sessions, service.pipeline(service.analysis()), retry_delay_seconds=0)

    def is_finished() -> bool:
        worker.run_once()
        return status_if_reachable(service, job) == JobStatus.SUCCEEDED

    wait_until(is_finished)

    assert crashes == [0]
    assert calls(service) == BATCHES
    assert_the_same_as_without_a_crash(service, job, video)
    engine.dispose()


def status_if_reachable(service: Service, job: IndexJob) -> JobStatus | None:
    try:
        return stored(service.sessions, job).status
    except OperationalError:
        return None
