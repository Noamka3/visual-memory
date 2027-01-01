"""Chooses one picture of a video and makes a small JPEG of it (docs/ARCHITECTURE.md, Section 11.9)."""

import time
from pathlib import Path
from threading import Event

from app.decoding.decoder import Decoder, DecoderCrashedError
from app.indexing.external_program import (
    LimitedOutput,
    OutputTooLargeError,
    ProgramTimeoutError,
)
from app.indexing.jpeg import fits_into
from app.indexing.media_commands import ffmpeg_command
from app.indexing.picture_filters import fit_into
from app.indexing.picture_quality import GreyPicture, is_usable, sharpness
from app.indexing.video_facts import VideoFacts

CANDIDATE_POSITIONS = (0.05, 0.10, 0.25, 0.50, 0.75)
# Pictures of a short video that are closer than this would be almost the same.
MIN_MS_BETWEEN_CANDIDATES = 500
# Such a video may have a single picture, at its very beginning, and nothing at any later position.
VERY_SHORT_MS = 1000
# With less time left, a run is not worth starting, and the decoder might not even have begun when it is over.
MIN_RUN_SECONDS = 2

MAX_JPEG_BYTES = 1_000_000
# ffmpeg's scale: 2 is the best, 31 the worst. The next one is used only if the JPEG is too large.
JPEG_QUALITIES = (3, 8, 15)

# Enough for a picture of 320 x 320 with its header.
MAX_GREY_BYTES = 320 * 320 + 100

GREY_FILTER = f"{fit_into(320, 320)},format=gray"
MAX_WIDTH, MAX_HEIGHT = 640, 1280
JPEG_FILTER = f"{fit_into(MAX_WIDTH, MAX_HEIGHT)},format=yuvj420p"


class ThumbnailMaker:
    def __init__(self, decoder: Decoder, run_timeout_seconds: float, max_seconds: float) -> None:
        """max_seconds is the time for the whole thumbnail, and must be more than one run may take."""
        self._decoder = decoder
        self._run_timeout_seconds = run_timeout_seconds
        self._max_seconds = max_seconds

    def make(self, video: Path, facts: VideoFacts, stop_requested: Event) -> bytes | None:
        """Returns None if no picture is good enough or can be read.

        Raises an error only if the service is shutting down, or no video can be decoded at the moment.
        """
        deadline = time.monotonic() + self._max_seconds
        best_position_ms = self._choose_position(video, facts, deadline, stop_requested)
        if best_position_ms is None:
            return None

        for quality in JPEG_QUALITIES:
            options = ["-vf", JPEG_FILTER, "-c:v", "mjpeg", "-q:v", str(quality)]
            jpeg = self._extract(video, facts, best_position_ms, options, MAX_JPEG_BYTES, deadline, stop_requested)
            if jpeg is not None and is_acceptable_jpeg(jpeg):
                return jpeg
        return None

    def _choose_position(self, video: Path, facts: VideoFacts, deadline: float, stop_requested: Event) -> int | None:
        """The position of the sharpest usable picture. The earlier one wins if two are equally sharp."""
        # Time is kept for the JPEG itself, so that slow candidates cannot use up everything.
        deadline_for_candidates = deadline - self._run_timeout_seconds
        options = ["-vf", GREY_FILTER, "-c:v", "pgm"]
        best_position_ms, best_sharpness = None, -1.0
        # ffmpeg counts the position from the first picture or sound, also in a file that starts late.
        for position_ms in candidate_positions_ms(facts.duration_ms - facts.start_ms):
            content = self._extract(
                video, facts, position_ms, options, MAX_GREY_BYTES, deadline_for_candidates, stop_requested
            )
            picture = GreyPicture.from_pgm(content) if content is not None else None
            if picture is None or not is_usable(picture):
                continue
            picture_sharpness = sharpness(picture)
            if picture_sharpness > best_sharpness:
                best_position_ms, best_sharpness = position_ms, picture_sharpness
        return best_position_ms

    def _extract(
        self,
        video: Path,
        facts: VideoFacts,
        position_ms: int,
        options: list[str],
        max_bytes: int,
        deadline: float,
        stop_requested: Event,
    ) -> bytes | None:
        """One picture of the video, straight into memory: there is no temporary file to clean up.

        The judged picture and the JPEG are taken by the same command, so they are the same picture.
        """
        remaining_seconds = deadline - time.monotonic()
        if remaining_seconds < MIN_RUN_SECONDS:
            return None
        position = ["-ss", f"{position_ms / 1000:.3f}"]
        one_picture = ["-map", f"0:{facts.stream_index}", "-frames:v", "1", *options, "-f", "image2pipe", "pipe:1"]
        command = ffmpeg_command(video, position, one_picture)
        output = LimitedOutput(max_bytes)
        try:
            timeout_seconds = min(self._run_timeout_seconds, remaining_seconds)
            has_succeeded = self._decoder.run(command, timeout_seconds, output.add, stop_requested)
        except (ProgramTimeoutError, OutputTooLargeError, DecoderCrashedError):
            return None
        return output.content if has_succeeded else None


def candidate_positions_ms(duration_ms: int) -> list[int]:
    """The places to look at. In a short video, those that nearly repeat the one before are left out."""
    if duration_ms <= VERY_SHORT_MS:
        return [0]
    positions = []
    for share in CANDIDATE_POSITIONS:
        position_ms = int(duration_ms * share)
        if not positions or position_ms - positions[-1] >= MIN_MS_BETWEEN_CANDIDATES:
            positions.append(position_ms)
    return positions


def is_acceptable_jpeg(content: bytes) -> bool:
    return len(content) <= MAX_JPEG_BYTES and fits_into(content, MAX_WIDTH, MAX_HEIGHT)
