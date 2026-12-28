"""The picture files of the visual evidence, in a directory that only this service writes.

    <root>/<job id>/<time in ms>.jpg    complete files, which the database refers to
    <root>/.incoming/<job id>/<random>/ files that ffmpeg is writing, for one run of ffmpeg

A file gets its final name by a rename, which happens completely or not at all. So a crash of the
service never leaves a half-written file under a final name. Files and names are also handed to the
disk (fsync), but whether they survive a loss of power depends on the disk and the system.
"""

import os
import shutil
from pathlib import Path
from uuid import UUID, uuid4


class EvidenceFiles:
    def __init__(self, root: Path) -> None:
        self._root = root

    def new_incoming_dir(self, job_id: UUID) -> Path:
        """An empty directory for ffmpeg. What an interrupted attempt left behind is removed.

        The name is always new: after a crash of the service, its ffmpeg can still run, and would write
        into a directory of the same name.
        """
        self.remove_incoming(job_id)
        incoming = self._root / ".incoming" / str(job_id) / uuid4().hex
        incoming.mkdir(parents=True)
        return incoming

    def remove_incoming(self, job_id: UUID) -> None:
        shutil.rmtree(self._root / ".incoming" / str(job_id), ignore_errors=True)

    def path(self, job_id: UUID, time_ms: int) -> Path:
        return self._root / str(job_id) / f"{time_ms}.jpg"

    def publish(self, incoming_files: dict[int, Path], job_id: UUID) -> None:
        """Gives the files, listed by their time, their final names. They are not referred to yet."""
        final_dir = self._root / str(job_id)
        final_dir.mkdir(exist_ok=True)
        for time_ms, incoming in incoming_files.items():
            _hand_to_the_disk(incoming)
            os.replace(incoming, self.path(job_id, time_ms))
        _hand_to_the_disk(final_dir)

    def sizes(self, job_id: UUID) -> dict[int, int]:
        """The size in bytes of every file, by its time."""
        return {int(file.stem): file.stat().st_size for file in (self._root / str(job_id)).glob("*.jpg")}

    def remove(self, job_id: UUID, times_ms: set[int]) -> None:
        for time_ms in times_ms:
            self.path(job_id, time_ms).unlink(missing_ok=True)

    def free_bytes(self) -> int:
        self._root.mkdir(parents=True, exist_ok=True)
        return shutil.disk_usage(self._root).free


def _hand_to_the_disk(path: Path) -> None:
    descriptor = os.open(path, os.O_RDONLY)
    try:
        os.fsync(descriptor)
    finally:
        os.close(descriptor)
