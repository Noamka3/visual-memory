"""AnalysisResults in the memory of the test, for fast tests without a database.

tests/integration/test_analysis_results.py checks that it follows the same rules as the real one.
"""

from dataclasses import dataclass, field
from uuid import UUID

from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, AnalysisOutcome, Provenance, SavedRun


@dataclass
class _Run:
    kind: AnalysisKind
    batch_count: int
    batches: list[AnalysedBatch] = field(default_factory=list)


class InMemoryAnalysisResults:
    def __init__(self) -> None:
        self._run_ids: dict[tuple[UUID, AnalysisKind, Provenance], int] = {}
        self._runs: dict[int, _Run] = {}
        self._outcomes: dict[tuple[UUID, AnalysisKind], tuple[int | None, AnalysisOutcome | None]] = {}

    def begin(
        self, job_id: UUID, video_id: UUID, kind: AnalysisKind, provenance: Provenance, batch_count: int
    ) -> SavedRun:
        run_id = self._run_ids.setdefault((video_id, kind, provenance), len(self._run_ids) + 1)
        run = self._runs.setdefault(run_id, _Run(kind, batch_count))
        if run.batch_count != batch_count:
            raise ValueError("the same video and method gave another number of batches than before")
        self._outcomes[job_id, kind] = (run_id, None)
        missing = [second for batch in run.batches for second in batch.missing_seconds]
        return SavedRun(run_id, len(run.batches), tuple(missing))

    def save_batch(self, job_id: UUID, run_id: int, batch: AnalysedBatch) -> None:
        batches = self._runs[run_id].batches
        if batch.number > len(batches):
            raise ValueError("a batch before this one is missing")
        if batch.number == len(batches):
            batches.append(batch)

    def complete(self, job_id: UUID, run_id: int) -> None:
        run = self._runs[run_id]
        if len(run.batches) != run.batch_count:
            raise ValueError("a batch is missing")
        self._outcomes[job_id, run.kind] = (run_id, AnalysisOutcome.COMPLETED)

    def skip(self, job_id: UUID, video_id: UUID, kind: AnalysisKind, outcome: AnalysisOutcome) -> None:
        self._outcomes[job_id, kind] = (None, outcome)

    def outcome(self, job_id: UUID, kind: AnalysisKind) -> AnalysisOutcome | None:
        return self._outcomes.get((job_id, kind), (None, None))[1]

    def evidence(self, job_id: UUID, kind: AnalysisKind) -> list:
        run_id = self._outcomes.get((job_id, kind), (None, None))[0]
        return [] if run_id is None else [item for batch in self._runs[run_id].batches for item in batch.evidence]
