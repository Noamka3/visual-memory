"""The only code that reads and writes the retrieval.thumbnails table."""

from uuid import UUID

from sqlalchemy import exists, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from app.db.models import ThumbnailRow


class ThumbnailRepository:
    """Works inside the caller's transaction, like IndexJobRepository."""

    def __init__(self, session: Session) -> None:
        self._session = session

    def save(self, job_id: UUID, jpeg: bytes) -> None:
        """Replaces the picture that an earlier attempt of the same job may have saved."""
        new_row = insert(ThumbnailRow).values(job_id=job_id, jpeg=jpeg)
        self._session.execute(new_row.on_conflict_do_update(index_elements=["job_id"], set_={"jpeg": jpeg}))

    def exists(self, job_id: UUID) -> bool:
        """Does not read the picture."""
        return self._session.scalar(select(exists().where(ThumbnailRow.job_id == job_id)))

    def find(self, job_id: UUID) -> bytes | None:
        return self._session.scalar(select(ThumbnailRow.jpeg).where(ThumbnailRow.job_id == job_id))
