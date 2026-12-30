"""Reads the facts about a video with ffprobe (docs/ARCHITECTURE.md, Section 6.2)."""

import errno
import hashlib
import json
import re
from collections.abc import Callable
from pathlib import Path
from threading import Event

from app.indexing.external_program import (
    LimitedOutput,
    OutputTooLargeError,
    ProgramTimeoutError,
    run_program,
)
from app.indexing.ffprobe_refusals import FfprobeRefusals
from app.indexing.media_commands import MAX_STREAMS, PICTURE_DECODERS, ffprobe_command
from app.indexing.packet_timeline import PacketTimeline, parse_seconds
from app.indexing.video_facts import (
    PICTURE_TOO_LARGE,
    AudioTrack,
    SubtitleTrack,
    VideoFacts,
    check_picture_size,
    checked_duration_ms,
)
from app.jobs.errors import ProcessingError, TemporaryProcessingError

DAMAGED = "The video file is damaged or incomplete."
NOT_READABLE_NOW = "The video could not be read at the moment."
TOOK_TOO_LONG = "Reading the video took too long."
NOT_SUPPORTED = "This kind of video is not supported."
TOO_MANY_STREAMS = "The video file contains too many streams."

CAT = "/bin/cat"

MAX_ANSWER_BYTES = 1_000_000
SCAN_BASE_SECONDS = 30
# Below this, the late start is only the small padding of the sound.
LATE_START_MS = 100
SCAN_BYTES_PER_EXTRA_SECOND = 10_000_000

FACTS = (
    "format=start_time,duration"
    ":stream=index,codec_type,codec_name,width,height,avg_frame_rate,r_frame_rate,channels,duration"
    ":stream_disposition=attached_pic:stream_side_data=rotation:stream_tags=language"
)
PACKET_TIMES = "packet=stream_index,pts_time,duration_time,flags"

# ffprobe reports a problem of the system as its negative errno. A damaged file has other codes.
TEMPORARY_ERRORS = {-errno.EIO, -errno.ENOMEM, -errno.EMFILE, -errno.ENFILE, -errno.EACCES, -errno.EAGAIN}

LANGUAGE_CODE = re.compile(r"[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8}){0,3}")


class _SuspectedDamageError(ProcessingError):
    """The file seems to be the problem, but a failing disk can look exactly the same."""


class VideoProbe:
    def __init__(self, ffprobe: str, timeout_seconds: float, max_scan_seconds: float) -> None:
        self._ffprobe = ffprobe
        self._timeout_seconds = timeout_seconds
        self._max_scan_seconds = max_scan_seconds

    def read(self, video: Path, stop_requested: Event) -> VideoFacts:
        """Raises ProcessingError only if the file is the reason, and not the disk it is on."""
        try:
            return self._read_facts(video, stop_requested)
        except _SuspectedDamageError:
            self.check_that_the_disk_works(video, stop_requested)
            raise

    def _read_facts(self, video: Path, stop_requested: Event) -> VideoFacts:
        refusals = FfprobeRefusals()
        answer = self._ask_for_facts(video, refusals, stop_requested)
        streams = answer.get("streams", [])
        # A cover picture is stored as a video stream too, and would make a song look like a video.
        pictures = [stream for stream in streams if _is_type(stream, "video") and not _is_cover(stream)]
        sounds = [stream for stream in streams if _is_type(stream, "audio")]
        if not pictures:
            raise _SuspectedDamageError("This file contains no video.")
        picture = pictures[0]
        # ffprobe may open JPEG and PNG for the sake of cover pictures. A video made of them stays refused.
        codec = picture.get("codec_name")
        if codec is not None and codec not in PICTURE_DECODERS:
            raise ProcessingError(NOT_SUPPORTED)

        width, height = _positive_int(picture.get("width")), _positive_int(picture.get("height"))
        if width is None or height is None:
            # ffprobe states no size for a VP9 picture that it may not decode.
            if refusals.picture_is_too_large:
                raise ProcessingError(PICTURE_TOO_LARGE)
            raise _SuspectedDamageError(DAMAGED)
        check_picture_size(width, height)

        start_ms = _start_ms(answer)
        duration_ms = _stated_duration_ms(answer, [picture, *sounds])
        # For a file that starts late, some files state the end and others the time between start and end.
        is_unclear = duration_ms is None or start_ms > LATE_START_MS
        if is_unclear:
            stream_indexes = {stream["index"] for stream in [picture, *sounds]}
            packets = self._scan(video, stream_indexes, picture["index"], stop_requested)
            # After a disk error in the middle, ffprobe ends as if the video were over: the end is too early.
            self.check_that_the_disk_works(video, stop_requested)
            duration_ms = packets.end_ms()

        rotation = _rotation(picture)
        is_on_its_side = rotation in (90, 270)
        return VideoFacts(
            start_ms=start_ms,
            duration_ms=duration_ms,
            stream_index=picture["index"],
            stream_indexes=tuple(stream["index"] for stream in [picture, *sounds]),
            width=height if is_on_its_side else width,
            height=width if is_on_its_side else height,
            rotation=rotation,
            average_frame_rate=_frame_rate(picture.get("avg_frame_rate")),
            nominal_frame_rate=_frame_rate(picture.get("r_frame_rate")),
            codec=picture.get("codec_name"),
            language=_language(picture),
            audio_tracks=tuple(
                AudioTrack(sound.get("codec_name"), _positive_int(sound.get("channels")), _language(sound))
                for sound in sounds
            ),
            subtitle_tracks=tuple(
                SubtitleTrack(stream.get("codec_name"), _language(stream))
                for stream in streams
                if _is_type(stream, "subtitle")
            ),
        )

    def _ask_for_facts(self, video: Path, refusals: FfprobeRefusals, stop_requested: Event) -> dict:
        answer = LimitedOutput(MAX_ANSWER_BYTES)
        options = ["-show_error", "-show_entries", FACTS, "-of", "json"]
        try:
            self._run_ffprobe(options, video, self._timeout_seconds, answer.add, stop_requested, refusals.add)
        except OutputTooLargeError:
            raise ProcessingError(DAMAGED) from None
        try:
            facts = json.loads(answer.content)
        except ValueError:
            # ffprobe stops in the middle of its answer if it may not decode a stream. It answers in JSON about
            # every other file, so otherwise it did not run properly.
            if refusals.decoder_was_refused:
                raise ProcessingError(NOT_SUPPORTED) from None
            if refusals.picture_is_too_large:
                raise ProcessingError(PICTURE_TOO_LARGE) from None
            raise TemporaryProcessingError(NOT_READABLE_NOW) from None

        # Some versions leave out what is too much, and others report an error.
        has_too_many_streams = "error" in facts and refusals.has_too_many_streams
        if has_too_many_streams or len(facts.get("streams", [])) > MAX_STREAMS:
            raise ProcessingError(TOO_MANY_STREAMS)

        # The exit code is 1 for every error, so only the error number tells them apart.
        if "error" in facts:
            is_temporary = facts["error"].get("code") in TEMPORARY_ERRORS
            raise TemporaryProcessingError(NOT_READABLE_NOW) if is_temporary else _SuspectedDamageError(DAMAGED)
        return facts

    def scan_packets(self, video: Path, facts: VideoFacts, stop_requested: Event) -> PacketTimeline:
        """What the file really contains. Reads all of it, but decodes nothing."""
        return self._scan(video, set(facts.stream_indexes), facts.stream_index, stop_requested)

    def _scan(self, video: Path, stream_indexes: set[int], picture_index: int, stop_requested: Event) -> PacketTimeline:
        timeline = PacketTimeline(stream_indexes, picture_index)
        options = ["-show_entries", PACKET_TIMES, "-of", "csv=p=0"]
        timeout_seconds = self._time_to_read_all(video)
        exit_code = self._run_ffprobe(options, video, timeout_seconds, timeline.add_output, stop_requested)
        if exit_code != 0:
            raise _SuspectedDamageError(DAMAGED)
        timeline.finish()
        return timeline

    def check_that_the_disk_works(self, video: Path, stop_requested: Event) -> None:
        """ffprobe calls a file damaged when the disk fails in the middle of it."""
        self.calculate_sha256(video, stop_requested)

    def calculate_sha256(self, video: Path, stop_requested: Event) -> str:
        """Reads the whole file once. Raises TemporaryProcessingError if the disk fails.

        A program of its own does the reading, so a disk that hangs cannot block the service. What it
        reads arrives in small pieces, and each is forgotten at once.
        """
        sha256 = hashlib.sha256()
        command = [CAT, str(video)]
        try:
            exit_code = _run(command, self._time_to_read_all(video), sha256.update, stop_requested)
        except _SuspectedDamageError:
            # Plain reading depends only on the disk, so here a passed time limit is the disk's fault.
            raise TemporaryProcessingError(NOT_READABLE_NOW) from None
        if exit_code != 0:
            raise TemporaryProcessingError(NOT_READABLE_NOW)
        return sha256.hexdigest()

    def _time_to_read_all(self, video: Path) -> float:
        try:
            size_bytes = video.stat().st_size
        except OSError as error:
            raise TemporaryProcessingError(NOT_READABLE_NOW) from error
        return scan_timeout_seconds(size_bytes, self._max_scan_seconds)

    def _run_ffprobe(
        self,
        options: list[str],
        video: Path,
        timeout_seconds: float,
        handle_output: Callable[[bytes], None],
        stop_requested: Event,
        handle_errors: Callable[[bytes], None] | None = None,
    ) -> int:
        command = ffprobe_command(self._ffprobe, video, options)
        return _run(command, timeout_seconds, handle_output, stop_requested, handle_errors)


def _run(
    command: list[str],
    timeout_seconds: float,
    handle_output: Callable[[bytes], None],
    stop_requested: Event,
    handle_errors: Callable[[bytes], None] | None = None,
) -> int:
    """run_program, with its failures translated into what they mean for the job."""
    try:
        exit_code = run_program(command, timeout_seconds, handle_output, stop_requested, handle_errors=handle_errors)
    except ProgramTimeoutError:
        raise _SuspectedDamageError(TOOK_TOO_LONG) from None
    except OSError as error:
        raise TemporaryProcessingError(NOT_READABLE_NOW) from error

    was_ended_by_the_system = exit_code < 0
    if was_ended_by_the_system:
        raise TemporaryProcessingError(NOT_READABLE_NOW)
    return exit_code


def scan_timeout_seconds(file_size_bytes: int, max_seconds: float) -> float:
    return min(SCAN_BASE_SECONDS + file_size_bytes / SCAN_BYTES_PER_EXTRA_SECOND, max_seconds)


def _stated_duration_ms(answer: dict, streams: list[dict]) -> int | None:
    """What the file says about its length: for the whole file, or else for its longest stream."""
    of_the_file = parse_seconds(answer.get("format", {}).get("duration"))
    if of_the_file is not None and of_the_file > 0:
        return checked_duration_ms(of_the_file)

    of_the_streams = [parse_seconds(stream.get("duration")) for stream in streams]
    usable = [seconds for seconds in of_the_streams if seconds is not None and seconds > 0]
    return checked_duration_ms(max(usable)) if usable else None


def _start_ms(answer: dict) -> int:
    start = parse_seconds(answer.get("format", {}).get("start_time"))
    return round(start * 1000) if start is not None and start > 0 else 0


def _is_type(stream: dict, codec_type: str) -> bool:
    return stream.get("codec_type") == codec_type


def _is_cover(stream: dict) -> bool:
    return stream.get("disposition", {}).get("attached_pic") == 1


def _positive_int(value: object) -> int | None:
    return value if isinstance(value, int) and value > 0 else None


def _rotation(stream: dict) -> int:
    """Clockwise or not does not matter here: 0, 90, 180 or 270, and 0 for anything unusual."""
    for side_data in stream.get("side_data_list", []):
        degrees = side_data.get("rotation")
        if isinstance(degrees, int) and degrees % 90 == 0:
            return degrees % 360
    return 0


def _frame_rate(value: object) -> float | None:
    """ffprobe writes a rate as a fraction, "30000/1001", and an unknown one as "0/0"."""
    match = re.fullmatch(r"(\d{1,10})/(\d{1,10})", str(value))
    if match is None:
        return None
    pictures, seconds = int(match[1]), int(match[2])
    return pictures / seconds if pictures > 0 and seconds > 0 else None


def _language(stream: dict) -> str | None:
    """The stated language code. It is free text in the file, so anything else than a code is dropped."""
    language = str(stream.get("tags", {}).get("language", ""))
    is_known = LANGUAGE_CODE.fullmatch(language) is not None and language != "und"
    return language if is_known else None
