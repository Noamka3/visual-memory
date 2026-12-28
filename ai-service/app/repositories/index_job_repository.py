"""The only code that reads and writes the retrieval.index_jobs table."""

from dataclasses import asdict
from datetime import datetime
from uuid import UUID

from sqlalchemy import select, update
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from app.db.models import IndexJobRow
from app.jobs.index_job import IndexJob, JobStatus


class IndexJobRepository:
    """Works inside the caller's transaction: the caller opens the session and commits.

    This lets several changes succeed or fail together, such as a job's result and its segments.
    """

    def __init__(self, session: Session) -> None:
        self._session = session

    def add_if_absent(self, job: IndexJob) -> None:
        """Saves a new job. A job with the same id that is already stored stays as it is."""
        # The fields of IndexJob have the same names as the columns of the table.
        self._session.execute(insert(IndexJobRow).values(asdict(job)).on_conflict_do_nothing(index_elements=["id"]))

    def find(self, job_id: UUID) -> IndexJob | None:
        row = self._session.scalar(select(IndexJobRow).where(IndexJobRow.id == job_id))
        return _to_job(row) if row else None

    def find_running(self) -> list[IndexJob]:
        rows = self._session.scalars(select(IndexJobRow).where(IndexJobRow.status == JobStatus.RUNNING))
        return [_to_job(row) for row in rows]

    def claim_next(self, now: datetime) -> IndexJob | None:
        """Marks the oldest job that may start now as running and returns it, or None if there is none."""
        may_start_now = IndexJobRow.retry_at.is_(None) | (IndexJobRow.retry_at <= now)
        oldest_waiting = (
            select(IndexJobRow)
            .where(IndexJobRow.status == JobStatus.QUEUED, may_start_now)
            .order_by(IndexJobRow.created_at, IndexJobRow.id)
            .limit(1)
            # Locks the job until the commit. A job that someone else has locked is skipped, not waited for.
            .with_for_update(skip_locked=True)
        )
        row = self._session.scalar(oldest_waiting)
        if row is None:
            return None

        started_job = _to_job(row).start(now)
        self._save(started_job, expected_status=JobStatus.QUEUED)
        return started_job

    def lock_running(self, job_id: UUID) -> bool:
        """True if the job runs. It then stays like that until the end of the transaction."""
        running = (IndexJobRow.id == job_id) & (IndexJobRow.status == JobStatus.RUNNING)
        return self._session.scalar(select(IndexJobRow.id).where(running).with_for_update()) is not None

    def set_current_step(self, job_id: UUID, step: str) -> None:
        """Changes nothing else. save_if_running would undo note_progress, with the older job it is given."""
        self._session.execute(update(IndexJobRow).where(IndexJobRow.id == job_id).values(current_step=step))

    def note_progress(self, job_id: UUID) -> None:
        """Belongs into the transaction that saves the new results."""
        self._session.execute(update(IndexJobRow).where(IndexJobRow.id == job_id).values(attempts_without_progress=0))

    def save_if_running(self, job: IndexJob) -> bool:
        """Saves what happened to a running job. Returns False, and saves nothing, if it no longer runs."""
        return self._save(job, expected_status=JobStatus.RUNNING)

    def _save(self, job: IndexJob, expected_status: JobStatus) -> bool:
        still_as_expected = (IndexJobRow.id == job.id) & (IndexJobRow.status == expected_status)
        result = self._session.execute(update(IndexJobRow).where(still_as_expected).values(asdict(job)))
        return result.rowcount == 1


def _to_job(row: IndexJobRow) -> IndexJob:
    return IndexJob(
        id=row.id,
        video_id=row.video_id,
        storage_key=row.storage_key,
        status=JobStatus(row.status),
        created_at=row.created_at,
        attempts=row.attempts,
        current_step=row.current_step,
        started_at=row.started_at,
        error_message=row.error_message,
        duration_ms=row.duration_ms,
        retry_at=row.retry_at,
        evidence_settings=row.evidence_settings,
        evidence_until_ms=row.evidence_until_ms,
        evidence_missing_seconds=tuple(row.evidence_missing_seconds),
        attempts_without_progress=row.attempts_without_progress,
        video_sha256=row.video_sha256,
    )
