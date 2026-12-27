"""The measures against pictures whose quality is known."""

import pytest

from app.indexing.picture_quality import GreyPicture, brightness, contrast, is_usable, sharpness
from tests.indexing.pictures import blurred, dimmed, noise, plain, slide

BLACK, WHITE = 0, 255
BRIGHT_SLIDE = slide(paper=250, ink=20)
DARK_SLIDE = slide(paper=18, ink=235)


@pytest.mark.parametrize(
    "picture",
    [
        pytest.param(BRIGHT_SLIDE, id="bright slide"),
        pytest.param(DARK_SLIDE, id="dark slide"),
        pytest.param(slide(paper=8, ink=235, lines=1), id="dark slide with one line"),
        pytest.param(slide(paper=255, ink=0, lines=1), id="white slide with one line"),
        pytest.param(blurred(BRIGHT_SLIDE), id="blurred slide: soft, but better than nothing"),
    ],
)
def test_pictures_that_show_something_are_usable(picture: GreyPicture) -> None:
    assert is_usable(picture)


@pytest.mark.parametrize(
    "picture",
    [
        pytest.param(plain(BLACK), id="black"),
        pytest.param(plain(WHITE), id="white"),
        pytest.param(plain(128), id="grey"),
        pytest.param(noise(level=8, strength=3), id="noise of a camera in the dark"),
        pytest.param(dimmed(BRIGHT_SLIDE, 0.05), id="slide that is still fading in"),
    ],
)
def test_pictures_that_show_nothing_are_not_usable(picture: GreyPicture) -> None:
    assert not is_usable(picture)


def test_a_dark_slide_can_be_darker_than_a_picture_that_shows_nothing() -> None:
    """Why the brightness alone cannot decide."""
    good, bad = slide(paper=8, ink=235, lines=1), plain(20)

    assert brightness(good) < brightness(bad)
    assert is_usable(good)
    assert not is_usable(bad)


@pytest.mark.parametrize("sharp", [BRIGHT_SLIDE, DARK_SLIDE], ids=["bright", "dark"])
def test_the_more_a_picture_is_blurred_the_less_sharp_it_is(sharp: GreyPicture) -> None:
    slightly, strongly = blurred(sharp, 1), blurred(sharp, 6)

    assert sharpness(sharp) > 3 * sharpness(slightly) > 9 * sharpness(strongly)


def test_a_dark_slide_is_as_good_as_a_bright_one() -> None:
    assert sharpness(DARK_SLIDE) == pytest.approx(sharpness(BRIGHT_SLIDE), rel=0.2)


def test_noise_is_less_sharp_than_text_but_it_does_count_as_sharpness() -> None:
    """A known weakness: strong noise looks like fine detail to this measure."""
    assert sharpness(plain(100)) == 0
    assert 0 < sharpness(noise(level=100, strength=10)) < sharpness(BRIGHT_SLIDE)


def test_the_measures_of_a_picture_calculated_by_hand() -> None:
    #  One white point in the middle of black. Its Laplacian is -4 * 90, that of its four neighbours is 90,
    #  and that of the four corners around it is 0.
    points = [0] * 25
    points[12] = 90
    picture = GreyPicture(5, 5, bytes(points))

    assert brightness(picture) == 90 / 25
    assert contrast(picture) == pytest.approx(17.636, abs=0.001)
    assert sharpness(picture) == pytest.approx((360**2 + 4 * 90**2) / 9)


@pytest.mark.parametrize("size", [(1, 1), (2, 2), (1, 50)])
def test_a_picture_without_an_inside_has_no_sharpness(size: tuple[int, int]) -> None:
    assert sharpness(GreyPicture(*size, bytes(size[0] * size[1]))) == 0


def test_a_picture_is_read_from_the_output_of_ffmpeg() -> None:
    assert GreyPicture.from_pgm(b"P5\n3 2\n255\nabcdef") == GreyPicture(3, 2, b"abcdef")


@pytest.mark.parametrize(
    "content",
    [b"", b"P5\n3 2\n255\nabcde", b"P5\n3 2\n255\nabcdefg", b"P5\n0 0\n255\n", b"P6\n1 1\n255\nabc", b"rubbish"],
)
def test_an_incomplete_or_different_picture_is_not_read(content: bytes) -> None:
    assert GreyPicture.from_pgm(content) is None
