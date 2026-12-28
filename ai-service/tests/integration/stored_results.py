"""DatabaseAnalysisResults, and a look at what it has saved."""

from uuid import UUID

from sqlalchemy import select

from app.db.models import AnalysisRunRow, JobAnalysisRow, PictureTextRow, PictureVectorRow, SpokenPartRow
from app.indexing.analysis_results import AnalysisKind, AnalysisOutcome
from app.indexing.database_analysis_results import DatabaseAnalysisResults
from app.ml.contracts import PictureText, PictureVector, SpokenPart, TextLine


class StoredResults(DatabaseAnalysisResults):
    def run(self, job_id: UUID, kind: AnalysisKind) -> AnalysisRunRow | None:
        """The run that the job used for this kind of analysis."""
        of_the_job = select(JobAnalysisRow.run_id).where(JobAnalysisRow.job_id == job_id, JobAnalysisRow.kind == kind)
        with self._sessions(expire_on_commit=False) as session:
            return session.scalar(select(AnalysisRunRow).where(AnalysisRunRow.id == of_the_job.scalar_subquery()))

    def runs_of_video(self, video_id: UUID, kind: AnalysisKind) -> list[AnalysisRunRow]:
        runs = select(AnalysisRunRow).where(AnalysisRunRow.video_id == video_id, AnalysisRunRow.kind == kind)
        with self._sessions(expire_on_commit=False) as session:
            return list(session.scalars(runs.order_by(AnalysisRunRow.id)))

    def batches_done(self, job_id: UUID, kind: AnalysisKind) -> int:
        run = self.run(job_id, kind)
        return 0 if run is None else run.batches_done

    def outcome(self, job_id: UUID, kind: AnalysisKind) -> AnalysisOutcome | None:
        query = select(JobAnalysisRow.outcome).where(JobAnalysisRow.job_id == job_id, JobAnalysisRow.kind == kind)
        with self._sessions() as session:
            return session.scalar(query)

    def evidence(self, job_id: UUID, kind: AnalysisKind) -> list:
        run = self.run(job_id, kind)
        return [] if run is None else self.evidence_of_run(run.id)

    def evidence_of_run(self, run_id: int) -> list:
        parts = select(SpokenPartRow).where(SpokenPartRow.run_id == run_id)
        texts = select(PictureTextRow).where(PictureTextRow.run_id == run_id).order_by(PictureTextRow.time_ms)
        vectors = select(PictureVectorRow).where(PictureVectorRow.run_id == run_id).order_by(PictureVectorRow.time_ms)
        with self._sessions() as session:
            return [
                *(
                    SpokenPart(row.start_ms, row.end_ms, row.text)
                    for row in session.scalars(parts.order_by(SpokenPartRow.batch_number, SpokenPartRow.position))
                ),
                *(
                    PictureText(row.time_ms, tuple(TextLine(**line) for line in row.lines))
                    for row in session.scalars(texts)
                ),
                *(
                    PictureVector(row.time_ms, tuple(float(value) for value in row.embedding))
                    for row in session.scalars(vectors)
                ),
            ]
