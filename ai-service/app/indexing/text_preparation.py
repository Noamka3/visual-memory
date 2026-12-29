"""Prepares the text of a segment for a text model (docs/ARCHITECTURE.md, Section 6.6).

The original text stays as it is, in the segment. Here a copy is made that only the model sees.
"""

import hashlib
import unicodedata
from collections.abc import Callable
from dataclasses import dataclass, field

from app.ml.answer_checks import InvalidAnswerError


@dataclass(frozen=True)
class PreparedText:
    # Not shown when the object is printed, because it quotes the video.
    content: str = field(repr=False)
    # Of the content. It is no secret-keeper: whoever guesses a short text can check the guess with it.
    sha256: str


def prepare_text(text: str) -> PreparedText:
    """Writes letters that look the same in the same way (Unicode NFC), and changes nothing else.

    Spaces, lines, capital letters and signs can have a meaning, for example in code and formulas.
    """
    content = unicodedata.normalize("NFC", text)
    return PreparedText(content, hashlib.sha256(content.encode()).hexdigest())


def split_to_fit(text: str, fits: Callable[[str], bool], max_pieces: int) -> list[str] | None:
    """Pieces that the model accepts, and that are the whole text when they are joined.

    A piece that is too long is divided near its middle, so no piece is a small rest of the text. None if
    there would be more than max_pieces: that is found out early, without dividing the rest.
    """
    pieces: list[str] = []
    # The last one comes next, so the pieces are found in the order of the text.
    waiting = [text]
    while waiting:
        # Everything that waits becomes at least one piece.
        if len(pieces) + len(waiting) > max_pieces:
            return None
        part = waiting.pop()
        if fits(part):
            pieces.append(part)
        elif len(part) == 1:
            # The model has no room for a single character, so it would never end.
            raise InvalidAnswerError
        else:
            middle = _find_middle(part)
            waiting += [part[middle:], part[:middle]]
    return pieces


def _find_middle(text: str) -> int:
    """After the line break closest to the middle, or else after a space, or else between two letters.

    Line breaks and spaces count only in the middle half. A title alone would be a very short piece, and
    weigh as much as a paragraph in the mean of all pieces.
    """
    middle = len(text) // 2
    first_place, last_place = len(text) // 4, len(text) - len(text) // 4 - 1
    for separator in ("\n", " "):
        found = (text.rfind(separator, first_place, middle), text.find(separator, middle, last_place))
        places = [place + 1 for place in found if place >= 0]
        if places:
            return min(places, key=lambda place: abs(place - middle))

    # A sign that belongs to the letter before it, like Hebrew vowels, stays with this letter.
    while middle < len(text) - 1 and unicodedata.combining(text[middle]):
        middle += 1
    return middle
