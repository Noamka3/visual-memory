"""Every kind of wrong answer is refused, whatever the model."""

import math
from pathlib import Path

import pytest

from app.ml.answer_checks import (
    INVALID_ANSWER,
    MAX_CHARACTERS,
    MAX_DIMENSIONS,
    MAX_TEXTS,
    InvalidAnswerError,
    check_picture_texts,
    check_picture_vectors,
    check_spoken_parts,
)
from app.ml.contracts import AudioClip, Picture, PictureText, PictureVector, SpokenPart, TextLine

# The clip starts late in the video. The times of an answer count from the start of the clip.
CLIP = AudioClip(Path("sound.wav"), 60_000, 70_000)
PICTURES = [Picture(1000, Path("1000.jpg"), "a" * 64), Picture(2000, Path("2000.jpg"), "b" * 64)]


def spoken(start_ms: int, end_ms: int, text: str = "word") -> SpokenPart:
    return SpokenPart(start_ms, end_ms, text)


def texts(*lines: TextLine) -> list[PictureText]:
    return [PictureText(1000, lines), PictureText(2000, ())]


@pytest.mark.parametrize(
    "parts",
    [
        pytest.param([], id="nobody speaks"),
        pytest.param([spoken(0, 10_000)], id="the whole clip"),
        pytest.param([spoken(0, 500), spoken(300, 800)], id="two people at once"),
        pytest.param([spoken(0, 500, "שלום")], id="Hebrew"),
        pytest.param([spoken(0, 500, "a\U0001f600")], id="a character outside the basic plane"),
    ],
)
def test_good_speech_is_accepted(parts: list[SpokenPart]) -> None:
    check_spoken_parts(parts, CLIP)


@pytest.mark.parametrize(
    "parts",
    [
        pytest.param([spoken(-1, 500)], id="before the clip"),
        pytest.param([spoken(9000, 10_001)], id="after the clip"),
        pytest.param([spoken(60_000, 60_500)], id="time of the video instead of the clip"),
        pytest.param([spoken(500, 400)], id="reversed"),
        pytest.param([spoken(500, 500)], id="empty time"),
        pytest.param([spoken(0.5, 500)], id="not whole milliseconds"),
        pytest.param([spoken(math.nan, 500)], id="not a number"),
        pytest.param([spoken(500, 600), spoken(0, 100)], id="wrong order"),
        pytest.param([spoken(0, 100), spoken(0, 100)], id="repeated"),
        pytest.param([spoken(0, 100, " \n")], id="blank"),
        pytest.param([spoken(0, 100, "a\x00")], id="character zero"),
        pytest.param([spoken(0, 100, "a\ud800")], id="half of a pair"),
        pytest.param([spoken(0, 100, "a" * (MAX_CHARACTERS + 1))], id="too long"),
        pytest.param([spoken(number, 9999) for number in range(MAX_TEXTS + 1)], id="too many"),
    ],
)
def test_wrong_speech_is_refused(parts: list[SpokenPart]) -> None:
    with pytest.raises(InvalidAnswerError):
        check_spoken_parts(parts, CLIP)


@pytest.mark.parametrize("confidence", [None, 0, 0.5, 1])
def test_good_picture_texts_are_accepted(confidence: float | None) -> None:
    check_picture_texts(texts(TextLine("line", confidence)), PICTURES)


@pytest.mark.parametrize("confidence", [-0.1, 1.1, math.nan, math.inf])
def test_an_impossible_confidence_is_refused(confidence: float) -> None:
    with pytest.raises(InvalidAnswerError):
        check_picture_texts(texts(TextLine("line", confidence)), PICTURES)


def test_a_blank_line_is_refused() -> None:
    with pytest.raises(InvalidAnswerError):
        check_picture_texts(texts(TextLine("", 0.5)), PICTURES)


def test_the_limit_of_texts_counts_all_pictures_together() -> None:
    half = tuple(TextLine("a", None) for _ in range(MAX_TEXTS // 2 + 1))
    with pytest.raises(InvalidAnswerError):
        check_picture_texts([PictureText(1000, half), PictureText(2000, half)], PICTURES)


@pytest.mark.parametrize(
    "times",
    [
        pytest.param([1000], id="missing"),
        pytest.param([1000, 1000], id="repeated"),
        pytest.param([1000, 2000, 3000], id="unexpected"),
        pytest.param([2000, 1000], id="mixed up"),
        pytest.param([1000, 2001], id="another picture"),
        pytest.param([], id="none"),
    ],
)
def test_every_picture_needs_exactly_its_own_answer(times: list[int]) -> None:
    with pytest.raises(InvalidAnswerError):
        check_picture_texts([PictureText(time_ms, ()) for time_ms in times], PICTURES)
    with pytest.raises(InvalidAnswerError):
        check_picture_vectors([PictureVector(time_ms, (1.0, 0.0)) for time_ms in times], PICTURES, 2)


def test_good_vectors_are_accepted() -> None:
    check_picture_vectors([PictureVector(1000, (0.0, -1.5)), PictureVector(2000, (3, 0.0))], PICTURES, 2)
    check_picture_vectors([PictureVector(1000, (1.1e-6, 0.0)), PictureVector(2000, (9e5, 0.0))], PICTURES, 2)


@pytest.mark.parametrize(
    "values",
    [
        pytest.param((1.0,), id="too short"),
        pytest.param((1.0, 1.0, 1.0), id="too long"),
        pytest.param((1.0, math.nan), id="not a number"),
        pytest.param((math.inf, 1.0), id="infinite"),
        pytest.param((1.0, -math.inf), id="minus infinite"),
        pytest.param((1e39, 1.0), id="too large for the database"),
        pytest.param((0.0, 0.0), id="no direction"),
        pytest.param((1e-46, 0.0), id="zero in the database"),
        pytest.param((1e-22, 1e-22), id="so small that it would match everything"),
        pytest.param((9e-7, 0.0), id="just too short"),
        pytest.param((1e-6, 0.0), id="just too short once it has 32 bits, like in the database"),
        pytest.param((1.1e6, 0.0), id="just too large"),
    ],
)
def test_wrong_vectors_are_refused(values: tuple[float, ...]) -> None:
    with pytest.raises(InvalidAnswerError):
        check_picture_vectors([PictureVector(1000, (1.0, 1.0)), PictureVector(2000, values)], PICTURES, 2)


@pytest.mark.parametrize("dimensions", [0, MAX_DIMENSIONS + 1])
def test_impossible_dimensions_are_refused(dimensions: int) -> None:
    vectors = [PictureVector(picture.time_ms, (1.0,) * dimensions) for picture in PICTURES]
    with pytest.raises(InvalidAnswerError):
        check_picture_vectors(vectors, PICTURES, dimensions)


def test_the_error_does_not_quote_the_answer() -> None:
    with pytest.raises(InvalidAnswerError) as caught:
        check_spoken_parts([spoken(5, 1, "a private sentence")], CLIP)
    assert str(caught.value) == INVALID_ANSWER
