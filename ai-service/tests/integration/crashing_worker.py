"""A worker in a process of its own, which kills itself with SIGKILL at a chosen place. Used by test_crashes.py.

    python -m tests.integration.crashing_worker <directory> <ffmpeg> <place> <number>

SIGKILL cannot be caught: no "finally", no rollback and no clean-up of the service runs. The database is
given in the environment, like for the real service.
"""

import os
import signal
import sys
from collections.abc import Callable
from pathlib import Path
from uuid import UUID

from sqlalchemy import event
from sqlalchemy.orm import Session, sessionmaker

from app.core.config import Settings
from app.db.engine import create_application_engine
from app.indexing.analysis_results import AnalysedBatch, AnalysisKind
from app.indexing.index_step import IndexStep
from app.jobs.worker import IndexJobWorker
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.search_index_repository import SearchIndexRepository
from tests.decoders import a_decoder
from tests.fakes.models import FakeImageEncoder, FakeSpeechRecognizer, FakeTextDetector, FakeTextEncoder
from tests.integration.stored_results import StoredResults
from tests.integration.test_analysis import Service

NOWHERE = "nowhere"
# In the transaction that saves a batch: everything is written, and nothing is committed.
BEFORE_COMMIT = "before commit"
# Right after a commit of such a transaction, before anything else happens.
AFTER_COMMIT = "after commit"
AFTER_AN_ANALYSIS = "after an analysis"
# Any AnalysisKind is a place too: while its model works. The text model works for two kinds.
TEXT_MODEL = "text model"

# The index of the job: the transaction that builds it, and the one that publishes it and ends the job.
BEFORE_BUILDING = "before building"
WHILE_BUILDING = "while building"
AFTER_BUILDING = "after building"
WHILE_PUBLISHING = "while publishing"
AFTER_THE_END = "after the end"


class Crash:
    """Counts how often the place is reached, and kills the process at the given time."""

    def __init__(self, place: str, number: int) -> None:
        self._place = place
        self._number = number
        self._times_reached = 0

    def reach(self, place: str) -> None:
        if place != self._place:
            return
        self._times_reached += 1
        if self._times_reached == self._number:
            os.kill(os.getpid(), signal.SIGKILL)


class CrashingResults(StoredResults):
    crash: Crash

    def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
        """Watches the commits themselves: if a batch needed two of them, the crash would come in between."""

        def after_commit(_: Session) -> None:
            self.crash.reach(AFTER_COMMIT)

        event.listen(Session, "after_commit", after_commit)
        super().save_batch(job_id, run_id, batch)
        event.remove(Session, "after_commit", after_commit)

    def complete(self, job_id: UUID, run_id: int) -> None:
        super().complete(job_id, run_id)
        self.crash.reach(AFTER_AN_ANALYSIS)


def crash_before_commit(crash: Crash) -> None:
    """The progress of the job is the last thing that is written in the transaction."""
    original = IndexJobRepository.note_progress

    def note_progress(repository: IndexJobRepository, job_id: UUID) -> None:
        original(repository, job_id)
        crash.reach(BEFORE_COMMIT)

    IndexJobRepository.note_progress = note_progress


def crash_around_the_index(crash: Crash) -> None:
    show_the_step, build, publish = IndexStep._show_the_step, IndexStep.build, IndexStep.publish
    add_segments = SearchIndexRepository.add_segments
    save_the_end = IndexJobWorker._save_the_end

    def after(original: Callable, place: str) -> Callable:
        def run(*arguments: object) -> None:
            original(*arguments)
            crash.reach(place)

        return run

    IndexStep._show_the_step = after(show_the_step, BEFORE_BUILDING)
    # Every row is written, and nothing is committed.
    SearchIndexRepository.add_segments = after(add_segments, WHILE_BUILDING)
    IndexStep.build = after(build, AFTER_BUILDING)
    # The index is active for this transaction only, and the job still runs.
    IndexStep.publish = after(publish, WHILE_PUBLISHING)
    IndexJobWorker._save_the_end = after(save_the_end, AFTER_THE_END)


def model_that_logs(kind: str, log: Path, crash: Crash) -> Callable[[int], None]:
    def before_call(_: int) -> None:
        with log.open("a") as lines:
            lines.write(f"{kind}\n")
        crash.reach(kind)

    return before_call


def main(directory: Path, ffmpeg: str, place: str, number: int) -> None:
    crash = Crash(place, number)
    crash_before_commit(crash)
    crash_around_the_index(crash)
    log = directory / "model-calls.txt"
    sessions = sessionmaker(create_application_engine(Settings()))
    service = Service(sessions, directory, a_decoder(None if ffmpeg == "ffmpeg" else ffmpeg))
    service.results = CrashingResults(sessions)
    service.results.crash = crash
    service.speech = FakeSpeechRecognizer(before_call=model_that_logs(AnalysisKind.SPEECH, log, crash))
    service.text = FakeTextDetector(before_call=model_that_logs(AnalysisKind.ON_SCREEN_TEXT, log, crash))
    service.vectors = FakeImageEncoder(before_call=model_that_logs(AnalysisKind.VISUAL_VECTORS, log, crash))
    service.text_vectors = FakeTextEncoder(before_call=model_that_logs(TEXT_MODEL, log, crash))
    service.pretend_that_the_models_are_real()

    worker = IndexJobWorker(sessions, service.pipeline(service.analysis()), retry_delay_seconds=0)
    while worker.run_once():
        pass


if __name__ == "__main__":
    main(Path(sys.argv[1]), sys.argv[2], sys.argv[3], int(sys.argv[4]))
