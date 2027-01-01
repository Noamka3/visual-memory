"""Takes the sound of a short time out of a video, as a temporary file for a speech model.

The sound must not move: a word spoken at 61.5 s has to be found at 61.5 s. Without care it does move,
because a file can have sound that begins after the picture, or a gap in the middle. ffmpeg leaves
these out, and everything after them comes too early. So they are filled with silence here.

But then sound that ffmpeg could not decode looks like silence too. So ffmpeg also lists the packets
that are in the file and the pieces that it decoded, and the two lists are compared.
"""

import re
import wave
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from fractions import Fraction
from pathlib import Path
from threading import Event
from uuid import UUID

from app.decoding.decoder import Decoder, DecoderCrashedError
from app.decoding.received_files import ExpectedFiles
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.external_program import OutputTooLargeError, ProgramTimeoutError
from app.indexing.media_commands import MediaCommand, ffmpeg_command
from app.indexing.missing_seconds import is_too_much_missing
from app.indexing.video_facts import VideoFacts
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import ProcessingError, TemporaryProcessingError
from app.ml.contracts import AudioClip

# To be raised whenever the same video would give other clips than before.
AUDIO_METHOD_VERSION = 1
SAMPLES_PER_SECOND = 16_000
# A shorter gap is not filled at once, but only when gaps add up to this.
SMALLEST_FILLED_GAP_SECONDS = 0.02
# A decoder can give out a piece up to about 50 ms later than the time of its packet.
MAX_DECODER_DELAY_MS = 100
# Each of the two lists. Fifteen minutes with 120 pictures a second need about 6 MB.
MAX_LIST_BYTES = 10_000_000
# For one clip and its two lists. Fifteen minutes of sound are 29 MB.
MAX_TEMPORARY_BYTES = 100_000_000
EXPECTED_FILES = ExpectedFiles(
    re.compile(r"sound\.wav|packets\.txt|decoded\.txt|report\.txt"),
    max_count=4,
    max_bytes=MAX_TEMPORARY_BYTES,
    required=frozenset({"sound.wav", "packets.txt", "decoded.txt", "report.txt"}),
)

NOT_STORED = "The sound of the video could not be stored."
SOUND_NOT_DECODABLE = "Part of the sound could not be read."
DISK_FULL = "There is not enough free disk space."


@dataclass(frozen=True)
class ExtractedSound:
    clip: AudioClip
    # False if there was nothing to decode in this time. The clip is then nothing but filled-in silence.
    has_sound: bool
    # Whole seconds of the video that have sound, which could not be decoded.
    missing_seconds: tuple[int, ...]


class _UndecodableError(Exception):
    """The file seems to be the problem, but a failing or a full disk can look the same."""


class AudioExtractor:
    def __init__(
        self,
        decoder: Decoder,
        files: EvidenceFiles,
        probe: VideoProbe,
        timeout_seconds: float,
        min_free_disk_bytes: int,
    ) -> None:
        self._decoder = decoder
        self._files = files
        self._probe = probe
        self._timeout_seconds = timeout_seconds
        self._min_free_disk_bytes = min_free_disk_bytes

    @property
    def decoder_identity(self) -> str:
        """Another decoder can give slightly other sound."""
        return self._decoder.identity

    @contextmanager
    def extract(
        self, job_id: UUID, video: Path, facts: VideoFacts, start_ms: int, end_ms: int, stop_requested: Event
    ) -> Iterator[ExtractedSound]:
        """The clip exists only inside the with block. It is removed at its end, whatever happens.

        What a killed service left behind is removed by the next attempt.
        """
        try:
            directory = self._files.new_incoming_dir(job_id)
            command = self._command(video, facts, start_ms, end_ms)
            self._run(command, directory, stop_requested)
            clip = AudioClip(directory / "sound.wav", start_ms, end_ms)
            yield self._examine(clip, directory, video, stop_requested)
        except _UndecodableError:
            self._check_free_disk()
            self._probe.check_that_the_disk_works(video, stop_requested)
            raise ProcessingError(SOUND_NOT_DECODABLE) from None
        finally:
            self._files.remove_incoming(job_id)

    def _run(self, command: MediaCommand, directory: Path, stop_requested: Event) -> None:
        try:
            has_succeeded = self._decoder.run_to_files(
                command, directory, EXPECTED_FILES, self._timeout_seconds, stop_requested, self._check_free_disk
            )
        except (ProgramTimeoutError, OutputTooLargeError):
            raise _UndecodableError from None
        except OSError as error:
            raise TemporaryProcessingError(NOT_STORED) from error
        if not has_succeeded:
            raise _UndecodableError
        self._check_free_disk()

    def _examine(self, clip: AudioClip, directory: Path, video: Path, stop_requested: Event) -> ExtractedSound:
        """Compares what is in the file with what ffmpeg could decode."""
        _check_length(clip)
        start_ms, end_ms = clip.start_ms, clip.end_ms
        in_the_file = _seconds_by_stream(directory / "packets.txt", start_ms, end_ms, MAX_DECODER_DELAY_MS)
        picture_seconds, sound_seconds = in_the_file.get(0, set()), in_the_file.get(1, set())
        heard_seconds = _seconds_by_stream(directory / "decoded.txt", start_ms, end_ms).get(0, set())

        # ffmpeg takes a disk that fails for the end of the video, and reports success. Then neither
        # picture nor sound reach the end. That can also be right, so the disk is asked.
        last_second_read = max(picture_seconds | sound_seconds, default=-1)
        reaches_the_end = last_second_read >= (end_ms - 1) // 1000 - 1
        if not reaches_the_end:
            self._probe.check_that_the_disk_works(video, stop_requested)

        missing = sound_seconds - heard_seconds
        if is_too_much_missing(missing, sound_seconds):
            raise _UndecodableError
        return ExtractedSound(clip, len(heard_seconds) > 0, tuple(sorted(missing)))

    def _command(self, video: Path, facts: VideoFacts, start_ms: int, end_ms: int) -> MediaCommand:
        length_seconds = Fraction(end_ms - start_ms, 1000)
        samples = round(length_seconds * SAMPLES_PER_SECOND)
        filters = ",".join(
            [
                # Counts the times from the start of the clip, and fills the start and the gaps with silence.
                f"asetpts=PTS-{_seconds(start_ms)}/TB",
                f"aresample={SAMPLES_PER_SECOND}:async=1:first_pts=0:min_hard_comp={SMALLEST_FILLED_GAP_SECONDS}",
                # Exactly the length that was asked for.
                f"apad=whole_len={samples}",
                f"atrim=end_sample={samples}",
            ]
        )
        picture, sound = f"0:{facts.stream_index}", f"0:{facts.sound_index}"
        # -copyts keeps the times of the file. -ss counts from the first picture or sound all the same.
        begin, length = _seconds(start_ms - facts.start_ms), _seconds(end_ms - start_ms)
        part_of_the_video = ["-copyts", "-ss", begin, "-t", length]
        clip_and_lists = [
            *["-map", sound, "-af", filters, "-ac", "1", "-c:a", "pcm_s16le", "sound.wav"],
            *["-map", picture, "-map", sound, "-c", "copy", "-f", "framecrc", "packets.txt"],
            *["-map", sound, "-f", "framecrc", "decoded.txt"],
        ]
        return ffmpeg_command(video, part_of_the_video, clip_and_lists)

    def _check_free_disk(self) -> None:
        if self._files.free_bytes() < self._min_free_disk_bytes:
            raise TemporaryProcessingError(DISK_FULL)


def _seconds(time_ms: int) -> str:
    return f"{time_ms / 1000:.3f}"


def _check_length(clip: AudioClip) -> None:
    """If the kind of sound changes in the middle, for example from mono to stereo, ffmpeg starts its
    filters anew. It then fills in silence a second time, and everything after it comes too late.
    """
    try:
        with wave.open(str(clip.file)) as sound:
            kind = (sound.getnchannels(), sound.getsampwidth(), sound.getframerate())
            length_ms = Fraction(sound.getnframes() * 1000, SAMPLES_PER_SECOND)
    except (wave.Error, EOFError) as error:
        raise DecoderCrashedError from error
    if kind != (1, 2, SAMPLES_PER_SECOND):
        raise DecoderCrashedError
    is_moved = abs(length_ms - clip.length_ms) > 1
    if is_moved:
        raise _UndecodableError


def _seconds_by_stream(
    report: Path, start_ms: int, end_ms: int, ignored_ms_before_next_second: int = 0
) -> dict[int, set[int]]:
    """For each stream in ffmpeg's report, the whole seconds of the video in which it has something.

    The report first states the unit of each stream, "#tb 0: 1/16000". Then a line for each piece
    follows, "0, 5000, 5000, 1024, 6, 0x03a40187": first the stream, and third the time in this unit.

    A packet right before the next second may be decoded in that second. If it is the only one in its
    own second, that second would seem to be missing, so such packets are ignored.
    """
    if report.stat().st_size > MAX_LIST_BYTES:
        raise _UndecodableError
    units: dict[int, Fraction] = {}
    seconds: dict[int, set[int]] = {}
    with report.open(encoding="ascii", errors="replace") as lines:
        for line in lines:
            if unit := re.match(r"#tb ([01]): (\d{1,18})/([1-9]\d{0,17})", line):
                units[int(unit[1])] = Fraction(int(unit[2]), int(unit[3]))
            elif piece := re.match(r"([01]), *-?\d{1,18}, *(\d{1,18}),", line):
                stream = int(piece[1])
                if stream not in units:
                    raise DecoderCrashedError
                time_ms = int(piece[2]) * units[stream] * 1000
                is_ignored = time_ms % 1000 >= 1000 - ignored_ms_before_next_second
                if start_ms <= time_ms < end_ms and not is_ignored:
                    seconds.setdefault(stream, set()).add(int(time_ms // 1000))
    return seconds
