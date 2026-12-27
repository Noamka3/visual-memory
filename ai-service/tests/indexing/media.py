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


def make_silent_video(path: Path) -> Path:
    ffmpeg(*PICTURE, "-c:v", "libx264", "-pix_fmt", "yuv420p", path)
    return path


def make_webm_without_duration(path: Path) -> Path:
    """Written to a pipe, like a live recording: ffmpeg cannot go back to the start to add the length."""
    command = ["ffmpeg", "-v", "error", *PICTURE, "-c:v", "libvpx", "-f", "webm", "-"]
    with path.open("wb") as file:
        subprocess.run(command, check=True, timeout=60, stdin=subprocess.DEVNULL, stdout=file)
    return path
