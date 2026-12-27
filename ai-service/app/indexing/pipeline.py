from dataclasses import replace
from threading import Event

from app.indexing.video_files import VideoFiles
from app.indexing.video_probe import VideoProbe
from app.jobs.index_job import IndexJob


class IndexingPipeline:
    """Everything that is done with a video. The next steps are added in Phase 2, steps 2.8 to 2.12."""

    def __init__(self, files: VideoFiles, probe: VideoProbe) -> None:
        self._files = files
        self._probe = probe

    def process(self, job: IndexJob, stop_requested: Event) -> IndexJob:
        """Returns the job with what was found out. Raises one of the errors in app.jobs.errors."""
        video = self._files.find(job.storage_key)
        facts = self._probe.read(video, stop_requested)
        return replace(job, duration_ms=facts.duration_ms)
