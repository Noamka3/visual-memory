"""Checks every answer of a model before it is saved. A model can be wrong in ways nobody expected.

The error never contains the answer, because an answer can quote private content of the video.
"""

from collections.abc import Sequence

from app.jobs.errors import ProcessingError
from app.ml.contracts import AudioClip, Picture, PictureText, PictureVector, SpokenPart

INVALID_ANSWER = "The analysis of the video gave an invalid result."

# For one batch. Far above what five minutes of speech or sixteen full slides contain.
MAX_TEXTS = 5000
MAX_CHARACTERS = 200_000
# The most that a column of type vector can hold, in numbers and in the size of a number.
MAX_DIMENSIONS = 16_000
MAX_VECTOR_VALUE = 3.4e38


class InvalidAnswerError(ProcessingError):
    """The same model would give the same answer again, so the job is not tried again."""

    def __init__(self) -> None:
        super().__init__(INVALID_ANSWER)


def check_spoken_parts(parts: Sequence[SpokenPart], clip: AudioClip) -> None:
    _check_texts([part.text for part in parts])
    for part in parts:
        # The database holds whole milliseconds.
        _require(isinstance(part.start_ms, int) and isinstance(part.end_ms, int))
        _require(0 <= part.start_ms < part.end_ms <= clip.length_ms)
    starts_ms = [part.start_ms for part in parts]
    _require(starts_ms == sorted(starts_ms))
    _require(len(set(parts)) == len(parts))


def check_picture_texts(answers: Sequence[PictureText], pictures: Sequence[Picture]) -> None:
    _check_pictures(answers, pictures)
    lines = [line for answer in answers for line in answer.lines]
    _check_texts([line.text for line in lines])
    for line in lines:
        # False for "not a number" too: every comparison with it is false.
        _require(line.confidence is None or 0 <= line.confidence <= 1)


def check_picture_vectors(answers: Sequence[PictureVector], pictures: Sequence[Picture], dimensions: int) -> None:
    _require(0 < dimensions <= MAX_DIMENSIONS)
    _check_pictures(answers, pictures)
    for answer in answers:
        _require(len(answer.values) == dimensions)
        # Also refuses "not a number" and infinity.
        _require(all(abs(value) <= MAX_VECTOR_VALUE for value in answer.values))
        # A vector of zeros has no direction, so it cannot be compared with another one.
        _require(any(answer.values))


def _check_pictures(answers: Sequence[PictureText | PictureVector], pictures: Sequence[Picture]) -> None:
    """Exactly one answer for each picture: none is missing, repeated, or about another picture."""
    _require([answer.time_ms for answer in answers] == [picture.time_ms for picture in pictures])


def _check_texts(texts: list[str]) -> None:
    _require(len(texts) <= MAX_TEXTS)
    _require(sum(len(text) for text in texts) <= MAX_CHARACTERS)
    _require(all(_is_usable(text) for text in texts))


def _is_usable(text: str) -> bool:
    """PostgreSQL accepts neither the character zero nor half of a surrogate pair."""
    is_blank = text.strip() == ""
    has_half_pair = any("\ud800" <= character <= "\udfff" for character in text)
    return not is_blank and "\x00" not in text and not has_half_pair


def _require(is_valid: bool) -> None:
    if not is_valid:
        raise InvalidAnswerError
