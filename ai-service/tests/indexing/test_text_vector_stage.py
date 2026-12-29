"""Making vectors of made-up texts with a simulated model, without a database."""

from collections.abc import Callable
from dataclasses import replace
from threading import Event
from types import SimpleNamespace
from uuid import uuid4

import pytest

from app.indexing.analysis_results import AnalysisKind, TextVector, TextVectorProblem
from app.indexing.analysis_stages import VideoToAnalyse
from app.indexing.text_preparation import prepare_text
from app.indexing.text_vector_stage import CHARACTERS_PER_BATCH, MAX_PIECES, TEXTS_PER_BATCH, TextVectorStage
from app.jobs.errors import ProcessingStoppedError
from app.ml.answer_checks import InvalidAnswerError
from tests.fakes.models import FakeTextEncoder

VIDEO = VideoToAnalyse(uuid4(), uuid4(), None, "a" * 64, SimpleNamespace(duration_ms=60_000), (), "")


def stage(texts: list[str], encoder: FakeTextEncoder | None = None) -> TextVectorStage:
    prepared = [prepare_text(text) for text in texts]
    return TextVectorStage(AnalysisKind.SPEECH_VECTORS, encoder or FakeTextEncoder(), prepared)


def vectors_of(a_stage: TextVectorStage) -> list[TextVector]:
    batches = range(a_stage.count_batches(VIDEO))
    return [vector for number in batches for vector in a_stage.analyse(VIDEO, number, Event()).evidence]


class ListedEncoder(FakeTextEncoder):
    """Gives a listed vector for each text."""

    def __init__(self, vectors: dict[str, tuple[float, ...]], max_characters: int) -> None:
        super().__init__(dimensions=2, max_characters=max_characters)
        self._vectors = vectors

    def vector_of(self, text: str) -> tuple[float, ...]:
        return self._vectors[text]


# --- Batches ---------------------------------------------------------------------------------------


def test_every_text_gets_the_vector_of_the_model_in_the_given_order() -> None:
    encoder = FakeTextEncoder()

    first, second = vectors_of(stage(["one", "two"], encoder))

    assert (first.text_sha256, first.values) == (prepare_text("one").sha256, encoder.vector_of("one"))
    assert (second.text_sha256, second.values) == (prepare_text("two").sha256, encoder.vector_of("two"))
    assert (first.piece_count, first.problem) == (1, None)


def test_there_is_nothing_to_do_without_texts() -> None:
    assert stage([]).count_batches(VIDEO) == 0


def test_a_batch_is_limited_by_the_number_of_texts() -> None:
    encoder = FakeTextEncoder()
    vectors_of(stage([f"text {number}" for number in range(2 * TEXTS_PER_BATCH + 1)], encoder))

    assert [len(texts) for texts in encoder.calls] == [TEXTS_PER_BATCH, TEXTS_PER_BATCH, 1]


def test_a_batch_is_limited_by_its_characters_too() -> None:
    size = CHARACTERS_PER_BATCH // 3
    encoder = FakeTextEncoder(max_characters=CHARACTERS_PER_BATCH)
    vectors_of(stage([str(number) * size for number in range(7)], encoder))

    assert [len(texts) for texts in encoder.calls] == [3, 3, 1]


def test_a_text_that_is_longer_than_a_batch_is_a_batch_of_its_own() -> None:
    encoder = FakeTextEncoder(max_characters=10 * CHARACTERS_PER_BATCH)
    a_stage = stage(["short", "x" * (CHARACTERS_PER_BATCH + 1), "also short"], encoder)

    assert len(vectors_of(a_stage)) == 3
    assert [len(texts) for texts in encoder.calls] == [1, 1, 1]


def test_the_model_never_gets_more_pieces_at_once_than_a_batch_may_have() -> None:
    encoder = FakeTextEncoder(max_characters=10)

    [vector] = vectors_of(stage(["x" * 10 * MAX_PIECES], encoder))

    assert vector.piece_count == MAX_PIECES
    assert [len(texts) for texts in encoder.calls] == [TEXTS_PER_BATCH, TEXTS_PER_BATCH]


def test_a_shutdown_is_noticed_between_two_calls_of_the_model() -> None:
    stop_requested = Event()
    encoder = FakeTextEncoder(max_characters=10, before_call=lambda _: stop_requested.set())

    with pytest.raises(ProcessingStoppedError):
        stage(["x" * 10 * MAX_PIECES], encoder).analyse(VIDEO, 0, stop_requested)
    assert len(encoder.calls) == 1


# --- Long texts ------------------------------------------------------------------------------------


def test_the_vector_of_a_long_text_is_the_mean_of_its_pieces() -> None:
    encoder = ListedEncoder({"left ": (1.0, 0.0), "right": (0.0, 3.0)}, max_characters=5)

    [vector] = vectors_of(stage(["left right"], encoder))

    assert (vector.values, vector.piece_count, vector.problem) == ((0.5, 1.5), 2, None)


@pytest.mark.parametrize("opposite", [(-1.0, -2.0), (-1.00000001, -2.0)], ids=["exactly", "apart from rounding"])
def test_pieces_that_cancel_each_other_give_no_vector_and_say_so(opposite: tuple[float, float]) -> None:
    encoder = ListedEncoder({"left ": (1.0, 2.0), "right": opposite, "ok": (1.0, 1.0)}, max_characters=5)

    cancelled, good = vectors_of(stage(["left right", "ok"], encoder))

    assert (cancelled.values, cancelled.piece_count) == (None, 2)
    assert cancelled.problem == TextVectorProblem.NO_DIRECTION
    assert good.values == (1.0, 1.0), "the other texts of the batch are not affected"


def test_a_text_with_too_many_pieces_gets_no_vector_and_the_model_is_not_asked() -> None:
    encoder = FakeTextEncoder(max_characters=10)

    too_long, short = vectors_of(stage(["x" * (10 * MAX_PIECES + 1), "short"], encoder))

    assert (too_long.values, too_long.piece_count) == (None, None)
    assert too_long.problem == TextVectorProblem.TOO_LONG
    assert short.values == encoder.vector_of("short")
    assert encoder.calls == [["short"]]


def test_a_piece_of_nothing_but_spaces_is_not_given_to_the_model() -> None:
    encoder = FakeTextEncoder(max_characters=10)

    [vector] = vectors_of(stage(["words" + " " * 40 + "more"], encoder))

    assert all(text.strip() for call in encoder.calls for text in call)
    assert vector.piece_count == sum(len(call) for call in encoder.calls)


# --- Wrong answers ---------------------------------------------------------------------------------


@pytest.mark.parametrize(
    "answer",
    [
        pytest.param([(1.0, 1.0)], id="one vector for two texts"),
        pytest.param([(1.0, 1.0), (1.0,)], id="another size"),
        pytest.param([(1.0, 1.0), (0.0, 0.0)], id="zeros"),
        pytest.param([(1.0, 1.0), (1e-22, 1e-22)], id="so small that it would match everything"),
        pytest.param([(1.0, 1.0), (1.0, float("nan"))], id="not a number"),
        pytest.param([(1.0, 1.0), (1.0, float("inf"))], id="infinite"),
        pytest.param([(1.0, 1.0), (1e39, 1.0)], id="too large for the database"),
    ],
)
def test_a_wrong_answer_is_an_error_and_not_an_empty_vector(
    answer: list[tuple[float, ...]], monkeypatch: pytest.MonkeyPatch
) -> None:
    encoder = FakeTextEncoder(dimensions=2)
    monkeypatch.setattr(encoder, "encode_documents", lambda texts: answer)

    with pytest.raises(InvalidAnswerError):
        vectors_of(stage(["one", "two"], encoder))


# --- The identity of the results -------------------------------------------------------------------


def provenance(texts: list[str], encoder: FakeTextEncoder | None = None, **changes: object) -> object:
    return stage(texts, encoder).provenance(replace(VIDEO, **changes))


def test_the_same_texts_and_model_give_the_same_identity() -> None:
    assert provenance(["one", "two"]) == provenance(["one", "two"], job_id=uuid4())


@pytest.mark.parametrize(
    "change",
    [
        pytest.param(lambda: provenance(["two", "one"]), id="another order: the batches would be others"),
        pytest.param(lambda: provenance(["one"]), id="fewer texts"),
        pytest.param(lambda: provenance(["one", "Two"]), id="another text"),
        pytest.param(lambda: provenance(["one", "two"], FakeTextEncoder(version="2")), id="another model"),
        pytest.param(lambda: provenance(["one", "two"], FakeTextEncoder(dimensions=9)), id="another size"),
        pytest.param(lambda: provenance(["one", "two"], sha256="b" * 64), id="another content of the video"),
    ],
)
def test_everything_that_changes_the_vectors_changes_the_identity(change: Callable[[], object]) -> None:
    assert change() != provenance(["one", "two"])


def test_the_identity_names_how_the_vectors_are_made() -> None:
    assert provenance(["one"]).method == "v1 document nfc halves<=64 mean batch=32/32000"


def test_neither_text_nor_vector_is_shown_when_the_result_is_printed() -> None:
    encoder = FakeTextEncoder(dimensions=2)
    batch = stage(["a private sentence"], encoder).analyse(VIDEO, 0, Event())

    printed = repr(batch)

    assert "private" not in printed
    assert str(encoder.vector_of("a private sentence")[0]) not in printed
