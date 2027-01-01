"""The background worker: takes waiting jobs one after the other (docs/ARCHITECTURE.md, Section 5.5).

Exactly one worker may run at a time: one ai-service process, started with one Uvicorn worker.
SingleWorkerLock enforces this on one computer.
"""

import logging
import traceback
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from threading import Event, Thread
from typing import Protocol

from sqlalchemy.exc import OperationalError, PendingRollbackError, SQLAlchemyError
from sqlalchemy.exc import TimeoutError as PoolTimeoutError
from sqlalchemy.orm import Session, sessionmaker

from app.jobs.errors import (
    NO_MEMORY,
    NOT_SAVED,
    JobNotRunningError,
    NotAvailableNowError,
    ProcessingError,
    ProcessingStoppedError,
    TemporaryProcessingError,
)
from app.jobs.index_job import DEFAULT_ATTEMPT_LIMITS, INTERRUPTED_TOO_OFTEN, AttemptLimits, IndexJob
from app.repositories.index_job_repository import IndexJobRepository

logger = logging.getLogger(__name__)

EXPECTED_ERRORS = (ProcessingError, ProcessingStoppedError, TemporaryProcessingError, JobNotRunningError)
UNEXPECTED_FAILURE = "The video could not be processed."

# The database is away, or too slow. The last one follows if a connection was lost earlier in a transaction.
OUTAGES = (OperationalError, PoolTimeoutError, PendingRollbackError)


class VideoProcessor(Protocol):
    """What the worker does with a job."""

    def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
        """Returns the job with its results. Ends early, with ProcessingStoppedError, when asked to stop."""

    def finish(self, session: Session, job: IndexJob) -> None:
        """What has to happen together with the success of the job, in the same transaction.

        The worker decides about the status of the job, so nothing here may change it. An error undoes
        all of it and ends the attempt.
        """


class IndexJobWorker:
    """Everything here runs in one thread, one thing after the other.

    So recovery can never touch a job that is being processed: it runs only between two jobs.
    """

    def __init__(
        self,
        sessions: sessionmaker[Session],
        processor: VideoProcessor,
        attempt_limits: AttemptLimits = DEFAULT_ATTEMPT_LIMITS,
        idle_seconds: float = 1,
        retry_delay_seconds: float = 30,
    ) -> None:
        self._sessions = sessions
        self._processor = processor
        self._attempt_limits = attempt_limits
        self._idle_seconds = idle_seconds
        self._retry_delay = timedelta(seconds=retry_delay_seconds)
        self._stop_requested = Event()
        # A daemon thread does not keep the process alive when a job takes longer than the shutdown.
        self._thread = Thread(target=self._run_until_stopped, name="index-job-worker", daemon=True)

        # Jobs may be left over from an earlier process, or from a database failure.
        self._must_recover = True
        self._database_is_available = True
        # The end of the last job, until the database has confirmed that it is saved: the job, and the
        # error if its processing ended early.
        self._ended_job: IndexJob | None = None
        self._ended_with: Exception | None = None

    def start(self) -> None:
        self._thread.start()

    def stop(self, timeout_seconds: float = 5) -> bool:
        """Takes no more jobs. Returns False if the current job needs longer; it ends with the process."""
        self._stop_requested.set()
        self._thread.join(timeout_seconds)
        return not self.is_alive()

    def is_alive(self) -> bool:
        """False before the start, after the end, and if a defect has ended the worker."""
        return self._thread.is_alive()

    def run_once(self) -> bool:
        """Processes the next job, after settling what an earlier failure left open.

        Returns False when the worker should rest: no job is waiting, or the database failed.
        """
        try:
            self._save_the_end()
            if self._must_recover:
                self.recover_interrupted_jobs()
                self._must_recover = False
            found_a_job = self._run_next_job()
        except SQLAlchemyError as error:
            self._handle_database_failure(error)
            return False
        except MemoryError:
            logger.warning("There was not enough memory for the worker")
            self._leave_the_job_to_recovery()
            return False

        if not self._database_is_available:
            logger.info("The worker can use the database again")
            self._database_is_available = True
        return found_a_job

    def recover_interrupted_jobs(self) -> None:
        """Every job that is marked as running was interrupted, because this worker is not running one."""
        with self._sessions.begin() as session:
            repository = IndexJobRepository(session)
            for job in repository.find_running():
                recovered_job = job.retry_or_fail(self._attempt_limits, INTERRUPTED_TOO_OFTEN)
                repository.save_if_running(recovered_job)
                logger.warning("Job %s was interrupted in attempt %s: %s", job.id, job.attempts, recovered_job.status)

    def _run_until_stopped(self) -> None:
        try:
            while not self._stop_requested.is_set():
                found_a_job = self.run_once()
                if not found_a_job:
                    self._stop_requested.wait(self._idle_seconds)
        except Exception as error:  # noqa: BLE001 - otherwise Python would print the text of the error
            # Not the error of a job. Going on could repeat it for ever, so the worker ends, and is_alive tells.
            logger.error("The worker has stopped because of a defect: %s", _describe(error))

    def _run_next_job(self) -> bool:
        with self._sessions.begin() as session:
            job = IndexJobRepository(session).claim_next(datetime.now(UTC))
        if job is None:
            return False

        # No transaction is open here, and no database connection is in use: a video can take minutes.
        logger.info("Job %s started, attempt %s", job.id, job.attempts)
        self._ended_job, self._ended_with = self._process(job)
        self._save_the_end()
        return True

    def _process(self, job: IndexJob) -> tuple[IndexJob, Exception | None]:
        """Returns the job, with its results if all went well, and otherwise the error."""
        try:
            return self._processor.process(job, self._stop_requested), None
        except Exception as error:  # noqa: BLE001 - one bad video must not stop the worker
            _log_early_end(job, error)
            return job, error

    def _finish(self, session: Session, job: IndexJob) -> Exception | None:
        """Returns the error if it failed. Then nothing of it is left, and the transaction can go on.

        The savepoint around it can fail as well, so the errors are judged here and not in the processor.
        """
        try:
            with session.begin_nested():
                self._processor.finish(session, job)
        except Exception as error:  # noqa: BLE001 - as in _process
            _log_early_end(job, error)
            return _judge_failed_finish(error)
        return None

    def _save_the_end(self) -> None:
        """Can be repeated: if an earlier try did save it, the job no longer runs and stays as it is."""
        if self._ended_job is None:
            return
        with self._sessions.begin() as session:
            repository = IndexJobRepository(session)
            if repository.lock_running(self._ended_job.id):
                saved_job = repository.find(self._ended_job.id)
                if self._ended_with is None:
                    self._ended_with = self._finish(session, self._ended_job)
                final_job = self._decide_the_end(self._ended_job, saved_job, self._ended_with)
                repository.save_if_running(final_job)
                logger.info("Job %s is now %s", final_job.id, final_job.status)
        self._ended_job, self._ended_with = None, None

    def _decide_the_end(self, processed_job: IndexJob, saved_job: IndexJob, error: Exception | None) -> IndexJob:
        """After an early end, saved_job counts: it has the step and the results that were reached."""
        match error:
            case None:
                # Saving a batch has changed the counter meanwhile, only in the database.
                counter = saved_job.attempts_without_progress
                return replace(processed_job, attempts_without_progress=counter).succeed()
            case ProcessingError():
                return saved_job.fail(str(error))
            case ProcessingStoppedError():
                return saved_job.give_back()
            case NotAvailableNowError():
                return saved_job.give_back(datetime.now(UTC) + self._retry_delay)
            case TemporaryProcessingError():
                # The time is saved with the job: it holds after a restart, and other jobs can go first.
                retry_at = datetime.now(UTC) + self._retry_delay
                return saved_job.retry_or_fail(self._attempt_limits, str(error), retry_at)
            case _:
                return saved_job.fail(UNEXPECTED_FAILURE)

    def _handle_database_failure(self, error: SQLAlchemyError) -> None:
        if self._database_is_available:
            logger.error("The worker cannot use the database: %s", type(error).__name__)
        self._database_is_available = False
        self._must_recover = True

        if not isinstance(error, OUTAGES):
            self._leave_the_job_to_recovery()

    def _leave_the_job_to_recovery(self) -> None:
        """Saving the same end again could fail for ever and block the queue. Recovery limits the attempts."""
        self._ended_job, self._ended_with = None, None
        self._must_recover = True


def _judge_failed_finish(error: Exception) -> Exception:
    """What may pass is a temporary problem. A row that the database refuses, for example, is a defect."""
    if isinstance(error, MemoryError):
        return TemporaryProcessingError(NO_MEMORY)
    if isinstance(error, OUTAGES):
        return TemporaryProcessingError(NOT_SAVED)
    return error


def _log_early_end(job: IndexJob, error: Exception) -> None:
    if isinstance(error, EXPECTED_ERRORS):
        logger.info("Job %s ended early: %s", job.id, _name_with_cause(error))
    else:
        logger.error("Job %s ended with an unexpected error: %s", job.id, _describe(error))


def _name_with_cause(error: Exception) -> str:
    if error.__cause__ is None:
        return type(error).__name__
    return f"{type(error).__name__}, caused by {type(error.__cause__).__name__}"


def _describe(error: Exception) -> str:
    """Only the type and the place: the text of an unknown error may quote private content."""
    place = "".join(traceback.format_tb(error.__traceback__))
    return f"{type(error).__name__}\n{place}"
