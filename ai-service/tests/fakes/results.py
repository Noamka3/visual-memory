"""AnalysisResults in the memory of the test. It survives a new attempt, and not the end of the process."""

from dataclasses import dataclass, field
from uuid import UUID

from app.indexing.analysis_results import AnalysedBatch, AnalysisKind, AnalysisOutcome, Provenance, SavedProgress


@dataclass
class _Analysis:
    provenance: Provenance
    batches: dict[int, AnalysedBatch] = field(default_factory=dict)


class InMemoryAnalysisResults:
    def __init__(self) -> None:
        self._analyses: dict[tuple[UUID, AnalysisKind], _Analysis] = {}
        self.outcomes: dict[tuple[UUID, AnalysisKind], AnalysisOutcome] = {}

    def begin(self, job_id: UUID, kind: AnalysisKind, provenance: Provenance) -> SavedProgress:
        analysis = self._analyses.get((job_id, kind))
        if analysis is None or analysis.provenance != provenance:
            self._analyses[job_id, kind] = _Analysis(provenance)
            self.outcomes.pop((job_id, kind), None)
            return SavedProgress()
        missing = [second for batch in analysis.batches.values() for second in batch.missing_seconds]
        return SavedProgress(len(analysis.batches), tuple(missing))

    def save_batch(self, job_id: UUID, kind: AnalysisKind, batch: AnalysedBatch) -> None:
        analysis = self._analyses[job_id, kind]
        if batch.provenance != analysis.provenance:
            raise ValueError("the batch was made in another way than the ones before")
        if batch.number > len(analysis.batches):
            raise ValueError("a batch before this one is missing")
        # The evidence is also the note that the batch is done, so there cannot be one without the other.
        analysis.batches[batch.number] = batch

    def finish(self, job_id: UUID, kind: AnalysisKind, outcome: AnalysisOutcome) -> None:
        if outcome != AnalysisOutcome.COMPLETED:
            self._analyses.pop((job_id, kind), None)
        self.outcomes[job_id, kind] = outcome

    def batches(self, job_id: UUID, kind: AnalysisKind) -> list[AnalysedBatch]:
        analysis = self._analyses.get((job_id, kind))
        return [] if analysis is None else [analysis.batches[number] for number in sorted(analysis.batches)]

    def evidence(self, job_id: UUID, kind: AnalysisKind) -> list:
        return [item for batch in self.batches(job_id, kind) for item in batch.evidence]
