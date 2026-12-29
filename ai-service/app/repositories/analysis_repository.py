"""The only code that reads and writes the tables of the analysis: runs, their results, and their use in jobs."""

from uuid import UUID

from sqlalchemy import insert, select, update
from sqlalchemy.dialects.postgresql import insert as insert_or_update
from sqlalchemy.orm import Session

from app.db.models import (
    AnalysisRunRow,
    JobAnalysisRow,
    PictureTextRow,
    PictureVectorRow,
    SpokenPartRow,
    TextVectorRow,
)
from app.indexing.analysis_results import (
    AnalysedBatch,
    AnalysisKind,
    AnalysisOutcome,
    Provenance,
    TextVector,
    TextVectorProblem,
)
from app.indexing.search_index import UsedAnalysis
from app.ml.contracts import PictureText, PictureVector, SpokenPart, TextLine


class AnalysisRepository:
    """Works inside the caller's transaction, like IndexJobRepository."""

    def __init__(self, session: Session) -> None:
        self._session = session

    def find_or_add_run(
        self, video_id: UUID, kind: AnalysisKind, provenance: Provenance, batch_count: int
    ) -> AnalysisRunRow:
        identity = {
            "video_id": video_id,
            "video_sha256": provenance.video_sha256,
            "kind": kind,
            "sound_track": provenance.sound_track,
            "source": provenance.source,
            "model_name": provenance.model.name,
            "model_version": provenance.model.version,
            "model_settings": provenance.model.settings,
            "is_simulated": provenance.model.is_simulated,
            "method": provenance.method,
            "dimensions": provenance.dimensions,
        }
        new_run = insert_or_update(AnalysisRunRow).values(**identity, batch_count=batch_count)
        self._session.execute(new_run.on_conflict_do_nothing(constraint="analysis_runs_identity_key"))
        # filter_by compares with IS NULL where the value is None.
        return self._session.scalars(select(AnalysisRunRow).filter_by(**identity)).one()

    def count_batch(self, run_id: int, batch: AnalysedBatch) -> bool:
        """Moves the run on by one batch. False if this batch is counted already."""
        is_next = (AnalysisRunRow.id == run_id) & (AnalysisRunRow.batches_done == batch.number)
        missing_seconds = AnalysisRunRow.missing_seconds.concat(list(batch.missing_seconds))
        result = self._session.execute(
            update(AnalysisRunRow)
            .where(is_next)
            .values(batches_done=AnalysisRunRow.batches_done + 1, missing_seconds=missing_seconds)
        )
        return result.rowcount == 1

    def find_run(self, run_id: int) -> AnalysisRunRow:
        return self._session.scalars(select(AnalysisRunRow).where(AnalysisRunRow.id == run_id)).one()

    def add_evidence(self, run_id: int, batch: AnalysedBatch) -> None:
        spoken_parts, texts, picture_vectors, text_vectors = [], [], [], []
        for position, item in enumerate(batch.evidence):
            match item:
                case SpokenPart():
                    place = {"run_id": run_id, "batch_number": batch.number, "position": position}
                    spoken_parts.append({**place, **vars(item)})
                case PictureText():
                    lines = [vars(line) for line in item.lines]
                    texts.append({"run_id": run_id, "time_ms": item.time_ms, "lines": lines})
                case PictureVector():
                    size = {"dimensions": len(item.values), "embedding": list(item.values)}
                    picture_vectors.append({"run_id": run_id, "time_ms": item.time_ms, **size})
                case TextVector():
                    embedding = None if item.values is None else list(item.values)
                    size = {"dimensions": batch.provenance.dimensions, "embedding": embedding}
                    details = {"piece_count": item.piece_count, "problem": item.problem}
                    text_vectors.append({"run_id": run_id, "text_sha256": item.text_sha256, **size, **details})
        for table, rows in (
            (SpokenPartRow, spoken_parts),
            (PictureTextRow, texts),
            (PictureVectorRow, picture_vectors),
            (TextVectorRow, text_vectors),
        ):
            if rows:
                self._session.execute(insert(table), rows)

    def set_job_analysis(
        self,
        job_id: UUID,
        video_id: UUID,
        kind: AnalysisKind,
        sound_track: int,
        run_id: int | None,
        outcome: AnalysisOutcome | None,
    ) -> None:
        """Replaces what an earlier attempt of the job has noted."""
        key = {"job_id": job_id, "video_id": video_id, "kind": kind, "sound_track": sound_track}
        content = {"run_id": run_id, "outcome": outcome}
        new_row = insert_or_update(JobAnalysisRow).values(**key, **content)
        self._session.execute(new_row.on_conflict_do_update(constraint="job_analyses_pkey", set_=content))

    def find_analyses_of_job(self, job_id: UUID, kinds: tuple[AnalysisKind, ...]) -> tuple[UsedAnalysis, ...]:
        """Always in the same order. Refuses a job in which one of these analyses has not ended."""
        rows = self._session.execute(
            select(JobAnalysisRow, AnalysisRunRow.is_simulated)
            .outerjoin(AnalysisRunRow, AnalysisRunRow.id == JobAnalysisRow.run_id)
            .where(JobAnalysisRow.job_id == job_id, JobAnalysisRow.kind.in_(kinds))
            .order_by(JobAnalysisRow.kind, JobAnalysisRow.sound_track)
        )
        analyses = []
        for row, is_simulated in rows:
            if row.outcome is None:
                raise ValueError("an analysis of the job is not finished")
            outcome = AnalysisOutcome(row.outcome)
            analyses.append(
                UsedAnalysis(AnalysisKind(row.kind), row.sound_track, outcome, row.run_id, bool(is_simulated))
            )
        if {analysis.kind for analysis in analyses} != set(kinds):
            raise ValueError("an analysis of the job is missing")
        return tuple(analyses)

    def find_spoken_parts(self, run_id: int) -> list[SpokenPart]:
        """In the order in which they were said."""
        rows = self._session.scalars(
            select(SpokenPartRow)
            .where(SpokenPartRow.run_id == run_id)
            .order_by(SpokenPartRow.start_ms, SpokenPartRow.batch_number, SpokenPartRow.position)
        )
        return [SpokenPart(row.start_ms, row.end_ms, row.text) for row in rows]

    def find_encoded_texts(self, run_id: int) -> dict[str, TextVectorProblem | None]:
        """The fingerprint of every text that the run has dealt with, and why it has no vector, if so."""
        rows = self._session.execute(
            select(TextVectorRow.text_sha256, TextVectorRow.problem).where(TextVectorRow.run_id == run_id)
        )
        return {sha256: TextVectorProblem(problem) if problem else None for sha256, problem in rows}

    def find_picture_texts(self, run_id: int) -> list[PictureText]:
        """In the order of time."""
        rows = self._session.scalars(
            select(PictureTextRow).where(PictureTextRow.run_id == run_id).order_by(PictureTextRow.time_ms)
        )
        return [PictureText(row.time_ms, tuple(TextLine(**line) for line in row.lines)) for row in rows]
