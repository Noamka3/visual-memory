"""How the processing of a video can end early. The worker decides what each one means for the job.

The texts are saved with the job and shown to the user: fixed words only, never a path, a file name,
or anything read from the video.
"""

NOT_SAVED = "The results could not be saved."
NO_MEMORY = "There is not enough free memory."


class ProcessingError(Exception):
    """The video itself is the problem. Trying again would not help, so the job fails."""


class TemporaryProcessingError(Exception):
    """The computer is the problem, for example a disk that does not answer. The job is tried again."""


class NotAvailableNowError(TemporaryProcessingError):
    """Something that every job needs is away. Nothing was tried, so the attempt does not count."""


class JobNotRunningError(Exception):
    """The job was ended or removed in the meantime. Nothing more may be saved for it."""


class ProcessingStoppedError(Exception):
    """The service is shutting down. The job goes back to the queue, and the attempt does not count."""
