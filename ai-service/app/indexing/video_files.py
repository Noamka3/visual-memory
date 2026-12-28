"""Finds the stored file of a video. The backend writes the files; this service only reads them."""

from dataclasses import dataclass
from pathlib import Path
from typing import Self

from app.jobs.errors import ProcessingError, TemporaryProcessingError

FILE_MISSING = "The video file is missing."
STORAGE_UNAVAILABLE = "The video storage is not available."
VIDEO_CHANGED = "The video file was changed."


@dataclass(frozen=True)
class FileState:
    """Differs after a change of the file, and costs nothing to look at.

    A program can restore the time of the last modification, and copying programs do. The system sets
    the second time itself, also when only the name or the permissions change: then some work is done
    again without need. What can still be missed is in docs/ARCHITECTURE.md, Section 6.4.
    """

    size_bytes: int
    modified_ns: int
    status_changed_ns: int

    def __str__(self) -> str:
        return f"{self.size_bytes}/{self.modified_ns}/{self.status_changed_ns}"


@dataclass(frozen=True)
class SourceVideo:
    """The file of a video, and its state when the work on it began."""

    file: Path
    state: FileState

    @classmethod
    def look_at(cls, file: Path) -> Self:
        try:
            return cls(file, _state_of(file))
        except OSError as error:
            raise TemporaryProcessingError(STORAGE_UNAVAILABLE) from error

    def has_changed(self) -> bool:
        try:
            return _state_of(self.file) != self.state
        except OSError:
            return True


class VideoFiles:
    def __init__(self, storage_dir: Path) -> None:
        self._storage_dir = storage_dir

    def find(self, storage_key: str) -> Path:
        """The real path of the file. A key or a link that leads out of the storage counts as missing."""
        try:
            storage = self._storage_dir.resolve(strict=True)
        except OSError as error:
            raise TemporaryProcessingError(STORAGE_UNAVAILABLE) from error

        try:
            path = (storage / storage_key).resolve(strict=True)
            is_usable = path.is_relative_to(storage) and path.is_file()
        except FileNotFoundError as error:
            raise ProcessingError(FILE_MISSING) from error
        except OSError as error:
            raise TemporaryProcessingError(STORAGE_UNAVAILABLE) from error

        if not is_usable:
            raise ProcessingError(FILE_MISSING)
        return path


def _state_of(file: Path) -> FileState:
    status = file.stat()
    return FileState(status.st_size, status.st_mtime_ns, status.st_ctime_ns)
