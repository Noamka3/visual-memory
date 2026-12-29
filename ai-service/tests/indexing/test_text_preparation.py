"""How a text is prepared for a text model. Every text here is made up."""

import random
import re
import unicodedata

import pytest

from app.indexing.text_preparation import prepare_text, split_to_fit
from app.ml.answer_checks import InvalidAnswerError

MAX_PIECES = 64


def fits(token_limit: int):
    """Like a real model: a word costs one token for four letters, and every text a few more for its prefix."""

    def fits_into_the_model(text: str) -> bool:
        tokens = sum((len(word) + 3) // 4 for word in re.findall(r"\S+", text))
        return 4 + tokens <= token_limit

    return fits_into_the_model


@pytest.mark.parametrize(
    "text",
    [
        pytest.param("def f(x):\n\tif x:\n        return x²", id="code"),
        pytest.param("O(log n) ≤ ½ ∑ xᵢ", id="mathematics"),
        pytest.param("\u200fעץ AVL\u200e הוא Balanced", id="Hebrew and English with marks of direction"),
        pytest.param("  a   b \n\n c ", id="spaces and lines"),
    ],
)
def test_nothing_that_can_have_a_meaning_is_changed(text: str) -> None:
    assert prepare_text(text).content == text


def test_the_same_letter_written_in_two_ways_is_the_same_text() -> None:
    assert prepare_text("cafe\u0301") == prepare_text("caf\u00e9")


@pytest.mark.parametrize("other", ["a  b", "A b", "a b ", "a\nb"])
def test_another_text_has_another_fingerprint(other: str) -> None:
    assert prepare_text(other).sha256 != prepare_text("a b").sha256


def test_the_text_is_not_shown_when_the_object_is_printed() -> None:
    assert "private" not in repr(prepare_text("a private sentence"))


def test_a_text_that_fits_stays_whole() -> None:
    assert split_to_fit("one two three", fits(50), MAX_PIECES) == ["one two three"]


def test_a_long_text_is_divided_at_lines_rather_than_inside_them() -> None:
    lines = [f"line {number} of the slide" for number in range(20)]

    pieces = split_to_fit("\n".join(lines), fits(40), MAX_PIECES)

    assert len(pieces) > 1
    assert all(piece.endswith("\n") for piece in pieces[:-1])


@pytest.mark.parametrize("text", ["Title\n" + "word " * 100, "word " * 100 + "\nPage 7"], ids=["title", "page number"])
def test_a_short_line_at_the_edge_does_not_become_a_piece_of_its_own(text: str) -> None:
    """In the mean of all pieces it would count as much as a long paragraph."""
    pieces = split_to_fit(text, lambda piece: len(piece) <= 300, MAX_PIECES)

    assert "".join(pieces) == text
    assert min(len(piece) for piece in pieces) > 100


def test_a_word_without_spaces_is_divided_too() -> None:
    pieces = split_to_fit("x" * 1000, fits(54), MAX_PIECES)

    assert "".join(pieces) == "x" * 1000
    assert {len(piece) for piece in pieces} == {125}


def test_no_character_is_lost_and_every_piece_fits() -> None:
    """Random texts of difficult parts, always the same ones."""
    chance = random.Random(1)
    parts = ["a", " ", "\n", "\t", "  ", "שלום", "word", "x²\n", "א\u05b8", "x" * 60, "\u200f", "🙂"]
    for _ in range(3000):
        text = "".join(chance.choice(parts) for _ in range(chance.randint(1, 60)))
        model = fits(chance.choice([5, 10, 50]))

        pieces = split_to_fit(text, model, max_pieces=10_000)

        assert "".join(pieces) == text
        assert all(model(piece) for piece in pieces)
        assert pieces == split_to_fit(text, model, max_pieces=10_000)
        assert not any(unicodedata.combining(piece[0]) for piece in pieces[1:])


def test_a_text_with_too_many_pieces_is_given_up_early() -> None:
    asked = []

    def nothing_long_fits(text: str) -> bool:
        asked.append(len(text))
        return len(text) <= 10

    assert split_to_fit("word " * 100_000, nothing_long_fits, MAX_PIECES) is None
    assert len(asked) < 2 * MAX_PIECES


def test_the_largest_allowed_number_of_pieces_is_accepted() -> None:
    assert len(split_to_fit("x" * 640, lambda text: len(text) <= 10, MAX_PIECES)) == 64
    assert split_to_fit("x" * 641, lambda text: len(text) <= 10, MAX_PIECES) is None


def test_a_model_without_room_for_one_character_ends_with_an_error() -> None:
    with pytest.raises(InvalidAnswerError):
        split_to_fit("abc", lambda text: False, MAX_PIECES)
