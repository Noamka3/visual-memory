"""The only code that reads and writes the tables of the search indexes: indexes, segments, and which one is active."""

from uuid import UUID

from sqlalchemy import ARRAY, Integer, bindparam, case, func, insert, select, update
from sqlalchemy.dialects.postgresql import insert as insert_or_update
from sqlalchemy.orm import Session

from app.db.models import (
    ActiveIndexRow,
    IndexAnalysisRow,
    IndexJobRow,
    JobIndexRow,
    PictureVectorRow,
    SearchIndexRow,
    SegmentRow,
)
from app.indexing.analysis_results import AnalysisKind, AnalysisOutcome
from app.indexing.search_index import SEGMENT_METHOD_VERSION, IndexOutcome, PublishableIndex, SearchIndex
from app.indexing.segment_content import SegmentContent


class SearchIndexRepository:
    """Works inside the caller's transaction, like IndexJobRepository."""

    def __init__(self, session: Session) -> None:
        self._session = session

    def find(self, index: SearchIndex) -> int | None:
        """The number of the index with the same identity, whichever job has built it."""
        same = (SearchIndexRow.video_id == index.video_id) & (SearchIndexRow.identity == index.identity)
        return self._session.scalar(select(SearchIndexRow.id).where(same))

    def add(self, index: SearchIndex, job_id: UUID) -> int:
        """Adds the index and what it was made from, but no segments yet. Returns its number."""
        content = {
            "video_id": index.video_id,
            "video_sha256": index.video_sha256,
            "is_simulated": index.is_simulated,
        }
        index_id = self._session.scalar(
            insert(SearchIndexRow).returning(SearchIndexRow.id),
            {
                **content,
                "identity": index.identity,
                "job_id": job_id,
                "segment_length_ms": index.settings.length_ms,
                "segment_overlap_ms": index.settings.overlap_ms,
                "method_version": SEGMENT_METHOD_VERSION,
                "missing_picture_seconds": list(index.missing_picture_seconds),
            },
        )
        analyses = [
            {
                **content,
                "index_id": index_id,
                "kind": analysis.kind,
                "sound_track": analysis.sound_track,
                "outcome": analysis.outcome,
                "run_id": analysis.run_id,
            }
            for analysis in index.analyses
        ]
        self._session.execute(insert(IndexAnalysisRow), analyses)
        return index_id

    def add_segments(self, index_id: int, contents: list[SegmentContent], vector_run_id: int | None) -> None:
        """The vector of a segment is the mean of those of its pictures. The database calculates it."""
        mean = func.avg(PictureVectorRow.embedding)
        # Opposite vectors can cancel each other. Zeros have no direction and could not be compared.
        usable_mean = case((func.vector_norm(mean) > 0, mean))
        is_in_the_segment = PictureVectorRow.time_ms == func.any(bindparam("picture_times_ms", type_=ARRAY(Integer)))
        visual_embedding = select(usable_mean).where(PictureVectorRow.run_id == vector_run_id, is_in_the_segment)

        rows = [
            {
                "index_id": index_id,
                "start_ms": content.segment.start_ms,
                "end_ms": content.segment.end_ms,
                "transcript": content.transcript,
                "ocr_text": content.written_text,
                "ocr_lines": [vars(line) for line in content.written_lines] or None,
                "picture_times_ms": list(content.picture_times_ms),
            }
            for content in contents
        ]
        # The table and not the class: only then can a value be calculated by the database for many rows.
        table = SegmentRow.__table__
        self._session.execute(insert(table).values(visual_embedding=visual_embedding.scalar_subquery()), rows)

    def set_job_index(self, job_id: UUID, video_id: UUID, index_id: int | None, outcome: IndexOutcome | None) -> None:
        """Replaces what an earlier attempt of the job has noted."""
        content = {"index_id": index_id, "outcome": outcome}
        new_row = insert_or_update(JobIndexRow).values(job_id=job_id, video_id=video_id, **content)
        self._session.execute(new_row.on_conflict_do_update(constraint="job_indexes_pkey", set_=content))

    def find_index_of_job(self, job_id: UUID) -> int | None:
        """None if nothing was analysed."""
        return self._session.scalars(select(JobIndexRow.index_id).where(JobIndexRow.job_id == job_id)).one()

    def find_publishable(self, index_id: int, job_id: UUID) -> PublishableIndex:
        """The index, as it is published by this job."""
        is_simulated = self._session.scalars(
            select(SearchIndexRow.is_simulated).where(SearchIndexRow.id == index_id)
        ).one()
        job_order = self._session.scalars(select(IndexJobRow.accepted_order).where(IndexJobRow.id == job_id)).one()
        completed = select(IndexAnalysisRow.kind, IndexAnalysisRow.sound_track).where(
            IndexAnalysisRow.index_id == index_id, IndexAnalysisRow.outcome == AnalysisOutcome.COMPLETED
        )
        analyses = frozenset((AnalysisKind(kind), track) for kind, track in self._session.execute(completed))
        return PublishableIndex(index_id, job_order, analyses, is_simulated)

    def activate_first(self, video_id: UUID, index_id: int, job_id: UUID) -> bool:
        """False if the video has an active index. Waits for a job that is just publishing the first one."""
        first = insert_or_update(ActiveIndexRow).values(video_id=video_id, index_id=index_id, job_id=job_id)
        result = self._session.execute(first.on_conflict_do_nothing(constraint="active_indexes_pkey"))
        return result.rowcount == 1

    def lock_active(self, video_id: UUID) -> tuple[int, UUID]:
        """The active index and the job that has published it. Nobody can replace it until the commit.

        Everything else has to be read afterwards, in statements of their own: a statement that waits for
        a lock still sees the other tables as they were before it waited.
        """
        active = select(ActiveIndexRow.index_id, ActiveIndexRow.job_id).where(ActiveIndexRow.video_id == video_id)
        index_id, job_id = self._session.execute(active.with_for_update()).one()
        return index_id, job_id

    def replace_active(self, video_id: UUID, index_id: int, job_id: UUID) -> None:
        """Belongs after lock_active, in the same transaction."""
        self._session.execute(
            update(ActiveIndexRow).where(ActiveIndexRow.video_id == video_id).values(index_id=index_id, job_id=job_id)
        )
