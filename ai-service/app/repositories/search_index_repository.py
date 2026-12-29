"""The only code that reads and writes the tables of the search indexes: indexes, segments, and which one is active."""

from dataclasses import dataclass
from uuid import UUID

from sqlalchemy import ARRAY, Integer, ScalarSelect, Text, bindparam, case, func, insert, select, update
from sqlalchemy.dialects.postgresql import insert as insert_or_update
from sqlalchemy.orm import Session

from app.db.models import (
    ActiveIndexRow,
    AnalysisRunRow,
    IndexAnalysisRow,
    IndexJobRow,
    JobIndexRow,
    PictureVectorRow,
    SearchIndexRow,
    SegmentRow,
    TextVectorRow,
)
from app.indexing.analysis_results import AnalysisKind, AnalysisOutcome
from app.indexing.search_index import (
    SEGMENT_METHOD_VERSION,
    IndexedAnalysis,
    IndexOutcome,
    PublishableIndex,
    SearchIndex,
    find_capabilities,
)
from app.indexing.segment_content import SegmentContent
from app.ml.answer_checks import MIN_VECTOR_LENGTH


@dataclass(frozen=True)
class VectorRuns:
    """The runs that have the vectors of an index. None for a kind that was not analysed."""

    pictures: int | None
    speech: int | None
    on_screen_text: int | None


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

    def add_segments(self, index_id: int, contents: list[SegmentContent], runs: VectorRuns) -> None:
        """The database copies the vectors of the texts, and calculates those of the pictures."""
        rows = [
            {
                "index_id": index_id,
                "start_ms": content.segment.start_ms,
                "end_ms": content.segment.end_ms,
                "transcript": content.transcript,
                "ocr_text": content.written_text,
                "ocr_lines": [vars(line) for line in content.written_lines] or None,
                "picture_times_ms": list(content.picture_times_ms),
                "transcript_sha256": content.transcript_sha256,
                "written_text_sha256": content.written_text_sha256,
            }
            for content in contents
        ]
        # The table and not the class: only then can a value be calculated by the database for many rows.
        table = SegmentRow.__table__
        vectors = {
            "visual_embedding": _mean_of_pictures(runs.pictures, "picture_times_ms"),
            "transcript_embedding": _vector_of_text(runs.speech, "transcript_sha256"),
            "ocr_embedding": _vector_of_text(runs.on_screen_text, "written_text_sha256"),
        }
        self._session.execute(insert(table).values(vectors), rows)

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
        index = self._session.scalars(select(SearchIndexRow).where(SearchIndexRow.id == index_id)).one()
        job_order = self._session.scalars(select(IndexJobRow.accepted_order).where(IndexJobRow.id == job_id)).one()
        capabilities = find_capabilities(self._find_analyses(index))
        return PublishableIndex(index_id, job_order, capabilities, index.is_simulated)

    def _find_analyses(self, index: SearchIndexRow) -> list[IndexedAnalysis]:
        rows = self._session.execute(
            select(IndexAnalysisRow, AnalysisRunRow.missing_seconds)
            .outerjoin(AnalysisRunRow, AnalysisRunRow.id == IndexAnalysisRow.run_id)
            .where(IndexAnalysisRow.index_id == index.id)
        )
        analyses = []
        for row, missing_seconds in rows:
            kind = AnalysisKind(row.kind)
            # A gap in the pictures can be one of the whole file, for example if its end was cut off.
            missing_evidence = [*(missing_seconds or []), *index.missing_picture_seconds]
            analyses.append(
                IndexedAnalysis(
                    kind,
                    row.sound_track,
                    AnalysisOutcome(row.outcome),
                    has_missing_evidence=len(missing_evidence) > 0,
                    has_usable_vector=self._has_usable_vector(index.id, kind),
                )
            )
        return analyses

    def _has_usable_vector(self, index_id: int, kind: AnalysisKind) -> bool:
        columns = {
            AnalysisKind.SPEECH_VECTORS: SegmentRow.transcript_embedding,
            AnalysisKind.ON_SCREEN_TEXT_VECTORS: SegmentRow.ocr_embedding,
        }
        if kind not in columns:
            return True
        with_vector = select(SegmentRow.id).where(SegmentRow.index_id == index_id, columns[kind].is_not(None))
        return self._session.scalar(select(with_vector.exists()))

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


def _mean_of_pictures(run_id: int | None, times_parameter: str) -> ScalarSelect:
    mean = func.avg(PictureVectorRow.embedding)
    # Opposite vectors can cancel each other. What is left has no direction and could not be compared.
    usable_mean = case((func.vector_norm(mean) >= MIN_VECTOR_LENGTH, mean))
    is_in_the_segment = PictureVectorRow.time_ms == func.any(bindparam(times_parameter, type_=ARRAY(Integer)))
    return select(usable_mean).where(PictureVectorRow.run_id == run_id, is_in_the_segment).scalar_subquery()


def _vector_of_text(run_id: int | None, sha256_parameter: str) -> ScalarSelect:
    is_this_text = TextVectorRow.text_sha256 == bindparam(sha256_parameter, type_=Text)
    return select(TextVectorRow.embedding).where(TextVectorRow.run_id == run_id, is_this_text).scalar_subquery()
