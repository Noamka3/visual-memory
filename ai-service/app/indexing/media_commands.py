"""The commands of ffprobe and ffmpeg for a video that nobody has checked (docs/ARCHITECTURE.md, Section 6.2).

Every such command is made here, so that none can miss a restriction. Both programs look into all streams
of a file before they do what they are asked for, and decode a little of each. So a restriction has to be
there from the start, and for streams that nobody needs as well.

This makes the part of ffmpeg that a video can reach smaller. The isolation is another matter: whoever finds
a defect in what is left is still in a container without rights (app/decoding).
"""

from dataclasses import dataclass
from pathlib import Path
from typing import Literal

from app.indexing.video_facts import MAX_PICTURE_PIXELS, MAX_SIDE_PIXELS

# The supported formats, each with the name of ffmpeg's decoder for it.
PICTURE_DECODERS = {"h264": "h264", "hevc": "hevc", "vp8": "vp8", "vp9": "vp9", "av1": "libdav1d"}
SOUND_DECODERS = {
    "aac": "aac",
    "mp3": "mp3float",
    "opus": "opus",
    "vorbis": "vorbis",
    "flac": "flac",
    "ac3": "ac3",
    "eac3": "eac3",
    # Uncompressed sound with 16 or 24 bits, as cameras write it.
    "pcm_s16le": "pcm_s16le",
    "pcm_s16be": "pcm_s16be",
    "pcm_s24le": "pcm_s24le",
    "pcm_s24be": "pcm_s24be",
}
# Subtitles and cover pictures. Nothing here uses them, but ffprobe refuses a whole file if it may not open
# a decoder for one of its streams.
UNUSED_STREAM_DECODERS = ("mov_text", "webvtt", "mjpeg", "png")

FFMPEG_DECODERS = (*PICTURE_DECODERS.values(), *SOUND_DECODERS.values())
FFPROBE_DECODERS = (*FFMPEG_DECODERS, *UNUSED_STREAM_DECODERS)

MAX_STREAMS = 16
# With one more, a file that has too many streams looks different from one that has just enough.
MAX_LISTED_STREAMS = MAX_STREAMS + 1

# Decoders fill a picture up to whole blocks, of 64 points at most, and ffmpeg counts those too. So this is
# the largest accepted picture, 8192 x 4320, with 64 points more on each side.
MAX_PADDING = 64
MAX_DECODED_PIXELS = (MAX_SIDE_PIXELS + MAX_PADDING) * (MAX_PICTURE_PIXELS // MAX_SIDE_PIXELS + MAX_PADDING)

# For each decoder. More of them are faster, but each keeps pictures in memory.
MAX_THREADS = 4


@dataclass(frozen=True)
class MediaCommand:
    program: Literal["ffprobe", "ffmpeg"]
    video: Path
    before_the_video: tuple[str, ...]
    after_the_video: tuple[str, ...] = ()

    def arguments(self, path_of_the_video: str) -> list[str]:
        """The decoder can know the video under another path than this service."""
        return [*self.before_the_video, "-i", f"file:{path_of_the_video}", *self.after_the_video]


def ffprobe_command(video: Path, options: list[str]) -> MediaCommand:
    return MediaCommand("ffprobe", video, ("-v", "error", *_restrictions(FFPROBE_DECODERS), *options))


def ffmpeg_command(video: Path, input_options: list[str], output_options: list[str]) -> MediaCommand:
    """input_options say what is read of the video, and output_options what is made of it.

    A file in output_options has no directory: it belongs into the one in which the program runs.
    """
    threads = str(MAX_THREADS)
    before_the_video = (
        *["-v", "quiet", "-nostdin", "-filter_threads", threads, "-filter_complex_threads", threads],
        *_restrictions(FFMPEG_DECODERS),
        *["-threads", threads, *input_options],
    )
    return MediaCommand("ffmpeg", video, before_the_video, tuple(output_options))


def _restrictions(decoders: tuple[str, ...]) -> list[str]:
    return [
        # Only local files, and only the two formats the backend accepts ("mov" reads MP4, "matroska" reads
        # WebM). Without this, a file could name another file or an address to read.
        *["-protocol_whitelist", "file", "-format_whitelist", "mov,matroska"],
        *["-codec_whitelist", ",".join(decoders)],
        # Also holds for a picture that turns out to be larger than the file has stated.
        *["-max_pixels", str(MAX_DECODED_PIXELS)],
        *["-max_streams", str(MAX_LISTED_STREAMS)],
    ]
