"""Lets ffmpeg look through one part of a video, and write the pictures that differ to a directory."""

import re
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from threading import Event

from app.indexing.external_program import (
    LimitedOutput,
    OutputTooLargeError,
    ProgramTimeoutError,
    run_program,
)
from app.indexing.media_commands import ffmpeg_command
from app.indexing.picture_filters import fit_into
from app.indexing.video_facts import VideoFacts
from app.indexing.video_probe import NOT_READABLE_NOW
from app.jobs.errors import TemporaryProcessingError

# A picture differs if one square of 8 x 8 points differs by this much for each point, on average. The
# squares are what makes one new line on a slide visible: over the whole picture it would vanish.
MIN_DIFFERENCE = 14
# ffmpeg's measure of a change of the whole picture, from 0 to 1.
CUT_SCORE = 0.3
# Without any difference, the same picture is written again after this time.
REPEAT_AFTER_MS = 30_000
JPEG_QUALITY = 3
# One line for each look and each cut: about 100,000 bytes for a part.
MAX_REPORT_BYTES = 1_000_000


class ExtractionError(Exception):
    """ffmpeg could not go through this part of the video."""


@dataclass(frozen=True)
class DifferentPictures:
    """The times are those of the file's own clock, as ffmpeg decoded them."""

    files: dict[int, Path]
    # Also contains the first picture, which begins this part.
    cuts_ms: set[int]
    # The whole seconds in which ffmpeg saw a picture, different or not.
    seconds_seen: set[int]


class FrameExtractor:
    def __init__(self, ffmpeg: str, look_ms: int, max_side: int) -> None:
        self._ffmpeg = ffmpeg
        self._look_ms = look_ms
        self._max_side = max_side

    @property
    def description(self) -> str:
        """Everything that decides which pictures come out."""
        return (
            f"look={self._look_ms} side={self._max_side} difference={MIN_DIFFERENCE} cut={CUT_SCORE}"
            f" repeat={REPEAT_AFTER_MS} quality={JPEG_QUALITY}"
        )

    def extract(
        self,
        video: Path,
        facts: VideoFacts,
        part: tuple[int, int],
        read_from_ms: int,
        directory: Path,
        timeout_seconds: float,
        stop_requested: Event,
        check_resources: Callable[[], None],
    ) -> DifferentPictures:
        """part is the start and the end of the part, in ms on the file's own clock.

        ffmpeg does not begin exactly where it is told to. So it begins at read_from_ms, before the part,
        and what it finds there is left out.
        """
        report = LimitedOutput(MAX_REPORT_BYTES)
        command = self._command(video, facts, part, read_from_ms, directory)
        try:
            exit_code = run_program(command, timeout_seconds, report.add, stop_requested, check_resources)
        except (ProgramTimeoutError, OutputTooLargeError) as error:
            raise ExtractionError from error
        except OSError as error:
            raise TemporaryProcessingError(NOT_READABLE_NOW) from error

        was_ended_by_the_system = exit_code < 0
        if was_ended_by_the_system:
            raise TemporaryProcessingError(NOT_READABLE_NOW)
        if exit_code != 0:
            raise ExtractionError

        start_ms, end_ms = part
        files = {int(file.stem): file for file in directory.glob("*.jpg")}
        inside = {time_ms: files[time_ms] for time_ms in sorted(files) if start_ms <= time_ms < end_ms}
        looks_ms, cuts_ms = _times_in(report.content, 0), _times_in(report.content, 1)
        return DifferentPictures(inside, cuts_ms, {time_ms // 1000 for time_ms in looks_ms})

    def _command(
        self, video: Path, facts: VideoFacts, part: tuple[int, int], read_from_ms: int, directory: Path
    ) -> list[str]:
        start_ms, end_ms = part
        # The first picture of every half second. With this unit, pts is its time in whole milliseconds.
        has_begun = f"gte(pts,{start_ms})"
        is_first = "isnan(prev_selected_pts)"
        is_in_a_new_half_second = f"gt(floor(pts/{self._look_ms}),floor(prev_selected_pts/{self._look_ms}))"
        look = f"settb=1/1000,select='{has_begun}*({is_first}+{is_in_a_new_half_second})'"
        threshold = MIN_DIFFERENCE * 64
        max_repeats = REPEAT_AFTER_MS // self._look_ms
        filters = (
            f"[0:{facts.stream_index}]{look},{fit_into(self._max_side, self._max_side)},split=3"
            "[looks][for_cuts][all_looks];"
            f"[looks]mpdecimate=hi={threshold}:lo={threshold}:frac=1:max={max_repeats},format=yuvj420p[pictures];"
            # The first picture is always reported: some versions of ffmpeg fail if there is nothing at all.
            f"[for_cuts]select='eq(n,0)+gt(scene,{CUT_SCORE})',scale=2:2[cuts];"
            "[all_looks]scale=2:2[report]"
        )
        times_in_ms = ["-fps_mode", "passthrough", "-enc_time_base", "1:1000"]
        # -copyts keeps the times of the file. -ss counts from the first picture or sound all the same.
        begin, length = _seconds(read_from_ms - facts.start_ms), _seconds(end_ms - read_from_ms)
        part_of_the_video = ["-copyts", "-ss", begin, "-t", length]
        pictures_and_report = [
            *["-filter_complex", filters],
            *["-map", "[pictures]", *times_in_ms, "-q:v", str(JPEG_QUALITY), "-frame_pts", "1", f"{directory}/%d.jpg"],
            *["-map", "[report]", "-map", "[cuts]", *times_in_ms, "-f", "framecrc", "pipe:1"],
        ]
        return ffmpeg_command(self._ffmpeg, video, part_of_the_video, pictures_and_report)


def _seconds(time_ms: int) -> str:
    return f"{time_ms / 1000:.3f}"


def _times_in(report: bytes, stream: int) -> set[int]:
    """A line is "0, 5000, 5000, 1, 6, 0x03a40187": first the stream, and third the time."""
    return {int(time) for time in re.findall(rb"^%d, *-?\d+, *(\d+)," % stream, report, re.MULTILINE)}
