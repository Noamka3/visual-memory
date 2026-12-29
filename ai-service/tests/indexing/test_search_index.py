"""When two indexes are the same one, and which index may replace the active one."""

from dataclasses import replace
from uuid import uuid4

import pytest

from app.indexing.analysis_results import AnalysisKind, AnalysisOutcome
from app.indexing.search_index import (
    Capability,
    IndexedAnalysis,
    IndexOutcome,
    PublishableIndex,
    SearchIndex,
    SegmentSettings,
    UsedAnalysis,
    decide_replacement,
    find_capabilities,
)
from app.indexing.segment_content import ShownPicture

SPEECH = UsedAnalysis(AnalysisKind.SPEECH, 0, AnalysisOutcome.COMPLETED, run_id=1, is_simulated=False)
NO_TEXT = UsedAnalysis(AnalysisKind.ON_SCREEN_TEXT, 0, AnalysisOutcome.NOT_AVAILABLE, run_id=None, is_simulated=False)
INDEX = SearchIndex(
    video_id=uuid4(),
    video_sha256="a" * 64,
    duration_ms=26_000,
    settings=SegmentSettings(10_000, 2000),
    analyses=(SPEECH, NO_TEXT),
    pictures=(ShownPicture(0, 500), ShownPicture(500, 1000)),
    missing_picture_seconds=(3,),
)


@pytest.mark.parametrize(
    "change",
    [
        {"video_sha256": "b" * 64},
        {"duration_ms": 26_001},
        {"settings": SegmentSettings(10_000, 1000)},
        {"settings": SegmentSettings(9000, 2000)},
        {"analyses": (replace(SPEECH, run_id=2), NO_TEXT)},
        {"analyses": (SPEECH, replace(NO_TEXT, outcome=AnalysisOutcome.NOTHING_TO_ANALYSE))},
        {"analyses": (replace(SPEECH, sound_track=1), NO_TEXT)},
        {"pictures": (ShownPicture(0, 500), ShownPicture(500, 1001))},
        {"pictures": (ShownPicture(0, 500),)},
        {"missing_picture_seconds": ()},
    ],
)
def test_everything_that_can_change_the_segments_makes_another_index(change: dict[str, object]) -> None:
    assert replace(INDEX, **change).identity != INDEX.identity


def test_the_same_parts_give_the_same_index() -> None:
    assert replace(INDEX, pictures=tuple(INDEX.pictures)).identity == INDEX.identity


def test_the_identity_does_not_grow_with_the_video() -> None:
    """It is part of a database index, whose entries are limited in size."""
    many_pictures = tuple(ShownPicture(time_ms, time_ms + 1) for time_ms in range(100_000))

    assert len(replace(INDEX, pictures=many_pictures).identity) == len(INDEX.identity)


def test_only_finished_analyses_count_as_analysed() -> None:
    assert INDEX.has_analyses
    assert not replace(INDEX, analyses=(NO_TEXT,)).has_analyses


def test_one_simulated_analysis_makes_the_index_simulated() -> None:
    assert not INDEX.is_simulated
    assert replace(INDEX, analyses=(SPEECH, replace(SPEECH, run_id=2, is_simulated=True))).is_simulated


# --- What an index can do, and what may replace it -------------------------------------------------

KINDS = AnalysisKind
DONE, NOTHING, NO_MODEL = (
    AnalysisOutcome.COMPLETED,
    AnalysisOutcome.NOTHING_TO_ANALYSE,
    AnalysisOutcome.NOT_AVAILABLE,
)


def indexed(kind: AnalysisKind, outcome: AnalysisOutcome, **details: bool) -> IndexedAnalysis:
    return IndexedAnalysis(kind, 0, outcome, **{"has_missing_evidence": False, "has_usable_vector": True, **details})


def index_of(*analyses: IndexedAnalysis, order: int = 1) -> PublishableIndex:
    return PublishableIndex(order, order, find_capabilities(analyses), is_simulated=False)


@pytest.mark.parametrize(
    ("source", "vectors", "expected"),
    [
        pytest.param(indexed(KINDS.SPEECH, DONE), indexed(KINDS.SPEECH_VECTORS, DONE), Capability.USABLE, id="usable"),
        pytest.param(
            indexed(KINDS.SPEECH, DONE),
            indexed(KINDS.SPEECH_VECTORS, DONE, has_usable_vector=False),
            Capability.MISSING,
            id="every vector is unusable",
        ),
        pytest.param(
            indexed(KINDS.SPEECH, DONE),
            indexed(KINDS.SPEECH_VECTORS, NOTHING),
            Capability.PROVEN_EMPTY,
            id="all of it was analysed and nobody speaks",
        ),
        pytest.param(
            indexed(KINDS.SPEECH, DONE, has_missing_evidence=True),
            indexed(KINDS.SPEECH_VECTORS, NOTHING),
            Capability.EMPTY,
            id="nobody speaks in what could be analysed",
        ),
        pytest.param(
            indexed(KINDS.SPEECH, NOTHING),
            indexed(KINDS.SPEECH_VECTORS, NOTHING),
            Capability.MISSING,
            id="no sound",
        ),
        pytest.param(
            indexed(KINDS.SPEECH, NO_MODEL),
            indexed(KINDS.SPEECH_VECTORS, NO_MODEL),
            Capability.MISSING,
            id="no speech model",
        ),
        pytest.param(
            indexed(KINDS.SPEECH, DONE), indexed(KINDS.SPEECH_VECTORS, NO_MODEL), Capability.MISSING, id="no text model"
        ),
    ],
)
def test_empty_missing_and_unusable_vectors_are_told_apart(
    source: IndexedAnalysis, vectors: IndexedAnalysis, expected: Capability
) -> None:
    assert find_capabilities([source, vectors])[KINDS.SPEECH_VECTORS, 0] == expected


def test_the_other_analyses_keep_their_meaning() -> None:
    """Speech in which nobody speaks is a finished analysis. A video without sound has none."""
    for outcome, expected in ((DONE, Capability.USABLE), (NOTHING, Capability.MISSING), (NO_MODEL, Capability.MISSING)):
        assert find_capabilities([indexed(KINDS.SPEECH, outcome)])[KINDS.SPEECH, 0] == expected


@pytest.mark.parametrize(
    ("active", "new", "is_allowed"),
    [
        (Capability.USABLE, Capability.USABLE, True),
        (Capability.USABLE, Capability.PROVEN_EMPTY, True),
        (Capability.USABLE, Capability.EMPTY, False),
        (Capability.USABLE, Capability.MISSING, False),
        (Capability.PROVEN_EMPTY, Capability.USABLE, True),
        (Capability.PROVEN_EMPTY, Capability.PROVEN_EMPTY, True),
        (Capability.PROVEN_EMPTY, Capability.EMPTY, True),
        (Capability.PROVEN_EMPTY, Capability.MISSING, False),
        (Capability.EMPTY, Capability.USABLE, True),
        (Capability.EMPTY, Capability.PROVEN_EMPTY, True),
        (Capability.EMPTY, Capability.EMPTY, True),
        (Capability.EMPTY, Capability.MISSING, False),
        *((Capability.MISSING, new, True) for new in Capability),
    ],
)
def test_what_may_replace_each_state(active: Capability, new: Capability, is_allowed: bool) -> None:
    key = (KINDS.SPEECH_VECTORS, 0)
    active_index = PublishableIndex(1, 1, {key: active}, is_simulated=False)
    new_index = PublishableIndex(2, 2, {key: new}, is_simulated=False)

    expected = IndexOutcome.PUBLISHED if is_allowed else IndexOutcome.WOULD_LOSE_ANALYSIS
    assert decide_replacement(new_index, active_index) == expected


SPEECH_ONLY = [indexed(KINDS.SPEECH, DONE)]
SPEECH_AND_TEXT = [*SPEECH_ONLY, indexed(KINDS.ON_SCREEN_TEXT, DONE)]


@pytest.mark.parametrize(
    ("new_order", "new", "active", "expected"),
    [
        (2, SPEECH_ONLY, SPEECH_ONLY, IndexOutcome.PUBLISHED),
        (2, SPEECH_AND_TEXT, SPEECH_ONLY, IndexOutcome.PUBLISHED),
        (2, SPEECH_ONLY, SPEECH_AND_TEXT, IndexOutcome.WOULD_LOSE_ANALYSIS),
        (0, SPEECH_AND_TEXT, SPEECH_ONLY, IndexOutcome.NEWER_JOB_PUBLISHED),
        (0, SPEECH_ONLY, SPEECH_AND_TEXT, IndexOutcome.NEWER_JOB_PUBLISHED),
    ],
)
def test_an_index_replaces_an_older_one_if_no_analysis_is_lost(
    new_order: int, new: list[IndexedAnalysis], active: list[IndexedAnalysis], expected: IndexOutcome
) -> None:
    assert decide_replacement(index_of(*new, order=new_order), index_of(*active, order=1)) == expected


def test_an_analysis_that_the_new_index_does_not_mention_is_lost() -> None:
    """Indexes from before the text vectors do not mention them."""
    with_vectors = [*SPEECH_ONLY, indexed(KINDS.SPEECH_VECTORS, DONE)]

    assert decide_replacement(index_of(*SPEECH_ONLY, order=2), index_of(*with_vectors)) == (
        IndexOutcome.WOULD_LOSE_ANALYSIS
    )
    assert decide_replacement(index_of(*with_vectors, order=2), index_of(*SPEECH_ONLY)) == IndexOutcome.PUBLISHED
