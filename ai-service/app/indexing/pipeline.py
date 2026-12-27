from app.jobs.index_job import IndexJob


class IndexingPipeline:
    """Everything that is done with a video. Its steps are added in Phase 2, steps 2.7 to 2.12."""

    def process(self, job: IndexJob) -> None:
        """Does nothing yet. The backend sends no jobs before step 2.14."""
