"""Grey pictures drawn in Python, with known faults, and videos made of them."""

import random
import subprocess
from pathlib import Path

from app.indexing.picture_quality import GreyPicture

WIDTH, HEIGHT = 320, 180


def plain(level: int) -> GreyPicture:
    return GreyPicture(WIDTH, HEIGHT, bytes([level]) * (WIDTH * HEIGHT))


def slide(paper: int, ink: int, lines: int = 7, seed: int = 1) -> GreyPicture:
    """Lines of small upright strokes, which look like text to the measures. Another seed is another text."""
    chance = random.Random(seed)
    points = bytearray([paper]) * (WIDTH * HEIGHT)
    for line in range(lines):
        top = 15 + line * 22
        for left in range(20, WIDTH - 20, 4):
            if chance.random() < 0.25:  # a space between two words
                continue
            for row in range(top + chance.randrange(4), top + 9):
                points[row * WIDTH + left] = ink
    return GreyPicture(WIDTH, HEIGHT, bytes(points))


def noise(level: int, strength: int) -> GreyPicture:
    chance = random.Random(1)
    return GreyPicture(
        WIDTH, HEIGHT, bytes(max(0, level + chance.randint(-strength, strength)) for _ in range(WIDTH * HEIGHT))
    )


def blurred(picture: GreyPicture, times: int = 4) -> GreyPicture:
    """Every point becomes the average of itself and its neighbours to the left, right, above and below."""
    points, width = picture.points, picture.width
    for _ in range(times):
        last = len(points) - 1
        points = bytes(
            (
                points[here]
                + points[max(here - 1, 0)]
                + points[min(here + 1, last)]
                + points[max(here - width, 0)]
                + points[min(here + width, last)]
            )
            // 5
            for here in range(len(points))
        )
    return GreyPicture(width, picture.height, points)


def dimmed(picture: GreyPicture, share: float) -> GreyPicture:
    return GreyPicture(picture.width, picture.height, bytes(int(point * share) for point in picture.points))


def make_video_of(pictures: list[tuple[GreyPicture, float]], path: Path) -> Path:
    """Shows every picture for the given number of seconds, at ten pictures in a second."""
    frames = b"".join(picture.points * round(seconds * 10) for picture, seconds in pictures)
    raw_input = ["-f", "rawvideo", "-pix_fmt", "gray", "-s", f"{WIDTH}x{HEIGHT}", "-r", "10", "-i", "-"]
    command = [
        "ffmpeg",
        "-v",
        "error",
        "-y",
        *raw_input,
        "-c:v",
        "libx264",
        "-pix_fmt",
        "yuv420p",
        "-crf",
        "12",
        str(path),
    ]
    subprocess.run(command, input=frames, check=True, timeout=60)
    return path
