"""Tiny videos for the tests, made by ffmpeg when they are needed. Nothing here is a real recording."""

import subprocess
from pathlib import Path

PICTURE = ["-f", "lavfi", "-i", "testsrc=size=64x48:rate=10:duration=2"]
SOUND = ["-f", "lavfi", "-i", "sine=duration=2"]
H264_AND_AAC = ["-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac"]


def ffmpeg(*arguments: str | Path) -> None:
    command = ["ffmpeg", "-v", "error", "-y", *map(str, arguments)]
    subprocess.run(command, check=True, timeout=60, stdin=subprocess.DEVNULL)


def make_video(path: Path, *options: str) -> Path:
    """Two seconds of a test picture, 64 x 48, with a tone."""
    ffmpeg(*PICTURE, *SOUND, *H264_AND_AAC, *options, path)
    return path


def make_webm_with(path: Path, *arguments: str | Path) -> Path:
    """A WebM with streams that the format does not allow. It only says that it is one, as an attacker would."""
    matroska = path.with_suffix(".mkv")
    ffmpeg(*arguments, matroska)
    path.write_bytes(matroska.read_bytes().replace(b"matroska", b"webm\0\0\0\0", 1))
    return path


def make_silent_video(path: Path) -> Path:
    ffmpeg(*PICTURE, "-c:v", "libx264", "-pix_fmt", "yuv420p", path)
    return path


def make_video_with_times(path: Path, times: list[float], picture: str = "testsrc2") -> Path:
    """One picture at each of these times, in seconds, exact to 1/90,000 of a second."""
    time_of_picture = "0"
    for number, seconds in enumerate(times):
        time_of_picture = f"if(eq(N,{number}),{seconds},{time_of_picture})"
    ffmpeg(
        *["-f", "lavfi", "-i", f"{picture}=size=160x90:rate=1:duration={len(times)}"],
        *["-vf", f"settb=1/90000,setpts='({time_of_picture})*90000'", "-fps_mode", "passthrough"],
        *["-enc_time_base", "1/90000", "-video_track_timescale", "90000"],
        *["-c:v", "libx264", "-pix_fmt", "yuv420p", "-bf", "0", path],
    )
    return path


def shorten_without_encoding(video: Path, length_ms: int) -> None:
    """Like a program that trims an MP4: the file states a shorter length, and still contains the rest."""
    content = bytearray(video.read_bytes())
    # Where the length is, counted from the name of each box. ffmpeg writes it in milliseconds.
    for box, distance in ((b"elst", 12), (b"mvhd", 20), (b"tkhd", 24)):
        place = content.index(box) + distance
        content[place : place + 4] = length_ms.to_bytes(4)
    video.write_bytes(content)


def make_webm_without_duration(path: Path) -> Path:
    """Written to a pipe, like a live recording: ffmpeg cannot go back to the start to add the length."""
    command = ["ffmpeg", "-v", "error", *PICTURE, "-c:v", "libvpx", "-f", "webm", "-"]
    with path.open("wb") as file:
        subprocess.run(command, check=True, timeout=60, stdin=subprocess.DEVNULL, stdout=file)
    return path
