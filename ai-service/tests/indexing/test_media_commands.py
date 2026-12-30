"""The commands themselves. What ffprobe and ffmpeg make of them is tested with real files."""

import math
from pathlib import Path

import pytest

from app.indexing.media_commands import MAX_DECODED_PIXELS, ffmpeg_command, ffprobe_command
from app.indexing.video_facts import check_picture_size

VIDEO = Path("/videos/video.mp4")
FFPROBE = ffprobe_command("/bin/ffprobe", VIDEO, ["-show_error"])
FFMPEG = ffmpeg_command("/bin/ffmpeg", VIDEO, ["-ss", "1.000"], ["-map", "0:0", "out.jpg"])


def value_of(option: str, command: list[str]) -> str:
    assert command.count(option) == 1
    return command[command.index(option) + 1]


def decoders_of(command: list[str]) -> set[str]:
    return set(value_of("-codec_whitelist", command).split(","))


@pytest.mark.parametrize("command", [FFPROBE, FFMPEG])
def test_every_restriction_comes_before_the_file_that_it_is_for(command: list[str]) -> None:
    before_the_file = command[: command.index("-i")]

    assert value_of("-protocol_whitelist", before_the_file) == "file"
    assert value_of("-format_whitelist", before_the_file) == "mov,matroska"
    assert value_of("-max_pixels", before_the_file) == "36194304"
    # One more than is accepted, so that a file with too many streams can be told from one with just enough.
    assert value_of("-max_streams", before_the_file) == "17"
    assert decoders_of(before_the_file)
    assert value_of("-i", command) == "file:/videos/video.mp4"


@pytest.mark.parametrize(("width", "height"), [(8192, 4320), (4320, 8192), (5948, 5948), (8190, 4320), (6000, 5898)])
def test_every_accepted_picture_can_be_decoded_with_its_padding(width: int, height: int) -> None:
    """Decoders fill a picture up to whole blocks, of 64 points at most, and ffmpeg counts those too."""
    check_picture_size(width, height)
    padded_width, padded_height = math.ceil(width / 64) * 64, math.ceil(height / 64) * 64

    assert padded_width * padded_height <= MAX_DECODED_PIXELS


def test_ffmpeg_may_only_use_the_decoders_of_the_supported_pictures_and_sounds() -> None:
    pictures = {"h264", "hevc", "vp8", "vp9", "libdav1d"}
    sounds = {"aac", "mp3float", "opus", "vorbis", "flac", "ac3", "eac3"}
    uncompressed_sounds = {"pcm_s16le", "pcm_s16be", "pcm_s24le", "pcm_s24be"}

    assert decoders_of(FFMPEG) == pictures | sounds | uncompressed_sounds


def test_only_ffprobe_may_also_open_subtitles_and_cover_pictures() -> None:
    assert decoders_of(FFPROBE) - decoders_of(FFMPEG) == {"mov_text", "webvtt", "mjpeg", "png"}
    assert decoders_of(FFMPEG) <= decoders_of(FFPROBE)


def test_ffmpeg_uses_four_threads_for_each_decoder_and_for_its_filters() -> None:
    decoding = FFMPEG[: FFMPEG.index("-i")]

    assert value_of("-threads", decoding) == "4"
    assert value_of("-filter_threads", FFMPEG) == "4"
    assert value_of("-filter_complex_threads", FFMPEG) == "4"


def test_no_other_module_opens_a_video_with_ffprobe_or_ffmpeg() -> None:
    """Whoever adds a command has to add it with the functions that are tested here."""
    application = Path(__file__).parents[2] / "app"

    with_an_input = [file.name for file in application.rglob("*.py") if '"-i"' in file.read_text(encoding="utf-8")]

    assert with_an_input == ["media_commands.py"]


def test_the_options_of_the_caller_keep_their_place() -> None:
    assert FFMPEG[FFMPEG.index("-ss") :] == ["-ss", "1.000", "-i", "file:/videos/video.mp4", "-map", "0:0", "out.jpg"]
    assert FFPROBE[-3:] == ["-show_error", "-i", "file:/videos/video.mp4"]
