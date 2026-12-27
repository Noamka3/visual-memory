"""Judges how well a small grey picture would serve as a thumbnail, by simple arithmetic."""

import re
from dataclasses import dataclass
from statistics import fmean, pstdev, pvariance

# Starting values, chosen from a few example pictures. They are no guarantee of a good picture.
# Contrast does most of the work: black, white, grey, a fade and dark noise all have almost none.
MIN_CONTRAST = 5
# There is no upper limit: a good white slide can have an average of 254 out of 255.
MIN_BRIGHTNESS = 5


@dataclass(frozen=True)
class GreyPicture:
    width: int
    height: int
    # One byte for each point, row after row: 0 is black, 255 is white.
    points: bytes

    @classmethod
    def from_pgm(cls, content: bytes) -> "GreyPicture | None":
        """Reads the simplest picture format there is: a line of text with the size, and then the points."""
        header = re.match(rb"P5\n(\d{1,5}) (\d{1,5})\n255\n", content)
        if header is None:
            return None
        width, height, points = int(header[1]), int(header[2]), content[header.end() :]
        is_complete = len(points) == width * height > 0
        return cls(width, height, points) if is_complete else None


def is_usable(picture: GreyPicture) -> bool:
    return brightness(picture) >= MIN_BRIGHTNESS and contrast(picture) >= MIN_CONTRAST


def brightness(picture: GreyPicture) -> float:
    return fmean(picture.points)


def contrast(picture: GreyPicture) -> float:
    """How far the points are from the average, typically."""
    return pstdev(picture.points)


def sharpness(picture: GreyPicture) -> float:
    """The variance of the Laplacian: how strongly points differ from their four neighbours.

    Sharp edges, such as letters, give large differences. In a blurred picture every point is almost
    the average of its neighbours. Only pictures of the same size can be compared.
    """
    points, width = picture.points, picture.width
    differences = []
    for row in range(1, picture.height - 1):
        first_in_row = row * width
        for here in range(first_in_row + 1, first_in_row + width - 1):
            neighbours = points[here - 1] + points[here + 1] + points[here - width] + points[here + width]
            differences.append(neighbours - 4 * points[here])
    return pvariance(differences) if differences else 0
