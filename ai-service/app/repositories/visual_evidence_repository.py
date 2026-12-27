"""The only code that reads and writes the retrieval.visual_evidence table."""

from dataclasses import dataclass
from uuid import UUID

from sqlalchemy import delete, func, insert, select
from sqlalchemy.orm import Session

from app.db.models import VisualEvidenceRow


@dataclass(frozen=True)
class VisualEvidence:
    """One kept picture. Job and time identify it, so a repeated attempt gives the same identity."""

    time_ms: int
    observed_until_ms: int
    width: int
    height: int
    size_bytes: int


class VisualEvidenceRepository:
    """Works inside the caller's transaction, like IndexJobRepository."""

    def __init__(self, session: Session) -> None:
        self._session = session

    def add(self, job_id: UUID, evidence: list[VisualEvidence]) -> None:
        rows = [{"job_id": job_id, **vars(picture)} for picture in evidence]
        if rows:
            self._session.execute(insert(VisualEvidenceRow), rows)

    def find_all(self, job_id: UUID) -> list[VisualEvidence]:
        """In the order of time."""
        rows = self._session.scalars(
            select(VisualEvidenceRow).where(VisualEvidenceRow.job_id == job_id).order_by(VisualEvidenceRow.time_ms)
        )
        return [
            VisualEvidence(row.time_ms, row.observed_until_ms, row.width, row.height, row.size_bytes) for row in rows
        ]

    def times(self, job_id: UUID) -> set[int]:
        return set(self._session.scalars(select(VisualEvidenceRow.time_ms).where(VisualEvidenceRow.job_id == job_id)))

    def total_bytes(self, job_id: UUID) -> int:
        total = select(func.coalesce(func.sum(VisualEvidenceRow.size_bytes), 0))
        return self._session.scalar(total.where(VisualEvidenceRow.job_id == job_id))

    def remove_all(self, job_id: UUID) -> None:
        self._session.execute(delete(VisualEvidenceRow).where(VisualEvidenceRow.job_id == job_id))
