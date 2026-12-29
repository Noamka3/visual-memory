"""Checks every answer of a model before it is saved. A model can be wrong in ways nobody expected.

The error never contains the answer, because an answer can quote private content of the video.
"""

import math
from array import array
from collections.abc import Sequence

from app.jobs.errors import ProcessingError
from app.ml.contracts import AudioClip, Picture, PictureText, PictureVector, SpokenPart

INVALID_ANSWER = "The analysis of the video gave an invalid result."

# For one batch. Far above what five minutes of speech or sixteen full slides contain.
MAX_TEXTS = 5000
MAX_CHARACTERS = 200_000
# The most numbers that a column of type vector can hold.
MAX_DIMENSIONS = 16_000
# pgvector adds up squares in 32 bits. Below a length of 1e-18 or above 1e18 the distances become wrong
# without an error: a tiny vector seems to match everything perfectly. Migration 0008 has the same limits.
MIN_VECTOR_LENGTH = 1e-6
MAX_VECTOR_LENGTH = 1e6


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
        _check_vector(answer.values, dimensions)


def check_text_vectors(vectors: Sequence[Sequence[float]], texts: Sequence[str], dimensions: int) -> None:
    _require(0 < dimensions <= MAX_DIMENSIONS)
    _require(len(vectors) == len(texts))
    for values in vectors:
        _check_vector(values, dimensions)


def is_comparable(values: Sequence[float]) -> bool:
    """False for a vector without a direction, and for "not a number" and infinity.

    Looks at the numbers as the database keeps them, in 32 bits: there a tiny number becomes zero.
    """
    stored_values = array("f", values)
    length = math.sqrt(sum(value * value for value in stored_values))
    return MIN_VECTOR_LENGTH <= length <= MAX_VECTOR_LENGTH


def _check_vector(values: Sequence[float], dimensions: int) -> None:
    _require(len(values) == dimensions)
    _require(is_comparable(values))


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
