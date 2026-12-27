"""Finds the stored file of a video. The backend writes the files; this service only reads them."""

from pathlib import Path

from app.jobs.errors import ProcessingError, TemporaryProcessingError

FILE_MISSING = "The video file is missing."
STORAGE_UNAVAILABLE = "The video storage is not available."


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
