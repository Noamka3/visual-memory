"""What is known about a video before its content is looked at, and the limits it has to keep."""

from dataclasses import dataclass

from app.jobs.errors import ProcessingError

MAX_DURATION_MS = 12 * 60 * 60 * 1000
MAX_SIDE_PIXELS = 8192
# 8192 x 4320, the largest common 8K picture. Decoders keep several whole pictures in memory.
MAX_PICTURE_PIXELS = 35_389_440

PICTURE_TOO_LARGE = "The picture of the video is too large."


@dataclass(frozen=True)
class AudioTrack:
    codec: str | None
    channels: int | None
    language: str | None


@dataclass(frozen=True)
class SubtitleTrack:
    codec: str | None
    language: str | None


@dataclass(frozen=True)
class VideoFacts:
    """Only the duration and the size are always known. Everything else can be missing in a good video.

    These are the file's own claims. They do not prove that the whole video can be decoded.
    """

    # All times are those of the file's own clock, which is also the clock of the browser's player. It
    # normally starts at 0, but the first picture or sound of a recording can have a later time.
    start_ms: int
    # The end on that clock, and so the length of the player's timeline.
    duration_ms: int
    # Which stream of the file is the picture: the file can hold sound and a cover picture too.
    stream_index: int
    # The picture and all sounds.
    stream_indexes: tuple[int, ...]
    # The size as the viewer sees it, after the rotation.
    width: int
    height: int
    rotation: int
    # The average, and the rate the file states. They differ when the time between pictures varies.
    average_frame_rate: float | None
    nominal_frame_rate: float | None
    codec: str | None
    language: str | None
    audio_tracks: tuple[AudioTrack, ...]
    subtitle_tracks: tuple[SubtitleTrack, ...]

    @property
    def has_audio(self) -> bool:
        return len(self.audio_tracks) > 0

    @property
    def sound_index(self) -> int | None:
        """Which stream of the file is the first sound."""
        return self.stream_indexes[1] if self.has_audio else None


def checked_duration_ms(seconds: float) -> int:
    """The only place that enforces the longest duration, whichever way a (finite) duration was found."""
    duration_ms = round(seconds * 1000)
    if duration_ms > MAX_DURATION_MS:
        raise ProcessingError("The video is longer than 12 hours.")
    return max(1, duration_ms)


def check_picture_size(width: int, height: int) -> None:
    is_too_large = max(width, height) > MAX_SIDE_PIXELS or width * height > MAX_PICTURE_PIXELS
    if is_too_large:
        raise ProcessingError(PICTURE_TOO_LARGE)
