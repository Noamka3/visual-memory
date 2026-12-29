"""Which evidence belongs to which segment. Segments of 10 s that overlap by 2 s: 0-10, 8-18, 16-26, ..."""

import pytest

from app.indexing.frame_selection import SelectionRule, choose_pictures
from app.indexing.segment_content import ShownPicture, WrittenLine, fill_segments
from app.indexing.segmentation import Segment, split_into_segments
from app.ml.contracts import PictureText, SpokenPart, TextLine

SEGMENTS = split_into_segments(26_000, 10_000, 2000)


def pictures_in_segments(pictures: list[ShownPicture], missing: tuple[int, ...] = ()) -> list[tuple[int, ...]]:
    contents = fill_segments(SEGMENTS, pictures, missing, spoken_parts=[], picture_texts=[])
    return [content.picture_times_ms for content in contents]


def transcripts(*parts: SpokenPart) -> list[str | None]:
    contents = fill_segments(SEGMENTS, [], (), list(parts), picture_texts=[])
    return [content.transcript for content in contents]


def text_at(time_ms: int, *lines: str) -> PictureText:
    return PictureText(time_ms, tuple(TextLine(line, 0.5) for line in lines))


def test_every_segment_is_there_also_without_any_evidence() -> None:
    contents = fill_segments(SEGMENTS, [], (), [], [])

    assert [content.segment for content in contents] == SEGMENTS
    assert all(content.transcript is None and content.written_lines == () for content in contents)


@pytest.mark.parametrize(
    ("start_ms", "end_ms", "expected"),
    [
        pytest.param(0, 100, [True, False, False], id="at the very beginning"),
        pytest.param(7900, 8000, [True, False, False], id="ends where the second begins"),
        pytest.param(7900, 8001, [True, True, False], id="reaches the second by one millisecond"),
        pytest.param(8500, 9500, [True, True, False], id="inside the overlap"),
        pytest.param(9999, 10_500, [True, True, False], id="begins in the last millisecond of the first"),
        pytest.param(10_000, 10_500, [False, True, False], id="begins where the first ends"),
        pytest.param(25_999, 26_000, [False, False, True], id="the last millisecond of the video"),
        pytest.param(0, 26_000, [True, True, True], id="all the time"),
    ],
)
def test_evidence_belongs_to_every_segment_it_overlaps(start_ms: int, end_ms: int, expected: list[bool]) -> None:
    in_segments = pictures_in_segments([ShownPicture(start_ms, end_ms)])
    assert [start_ms in times for times in in_segments] == expected

    spoken = transcripts(SpokenPart(start_ms, end_ms, "word"))
    assert [text == "word" for text in spoken] == expected


def test_a_slide_that_stays_is_found_in_later_segments_too() -> None:
    """It is kept only once, at its beginning. By that time alone, the later segments would have no picture."""
    slide, next_slide = ShownPicture(500, 20_000), ShownPicture(20_000, 26_000)

    assert pictures_in_segments([slide, next_slide]) == [(500,), (500,), (500, 20_000)]


def test_a_picture_of_a_very_short_moment_is_not_lost() -> None:
    assert pictures_in_segments([ShownPicture(4000, 4001)]) == [(4000,), (), ()]


def test_a_picture_is_not_assumed_where_nothing_could_be_seen() -> None:
    """Kept at 1 s, and the next look that worked was at 20 s. From 8 s on nobody knows what was shown."""
    picture = ShownPicture(1000, 20_000)

    assert pictures_in_segments([picture], missing=tuple(range(8, 20))) == [(1000,), (), ()]
    seen_again_at_17 = tuple(second for second in range(8, 20) if second != 17)
    assert pictures_in_segments([picture], missing=seen_again_at_17) == [(1000,), (1000,), (1000,)]


def test_a_kept_picture_is_not_lost_if_its_own_second_counts_as_missing() -> None:
    """Happens where two parts of the evidence meet: the first part did not see the second that the next one saw."""
    assert pictures_in_segments([ShownPicture(11_500, 12_000)], missing=(11,)) == [(), (11_500,), ()]


def test_only_the_own_second_of_a_picture_counts_as_seen_although_it_is_missing() -> None:
    """The second segment, from 8 to 18 s, saw nothing. That the picture is seen again at 18 s is not its business."""
    picture = ShownPicture(7500, 26_000)

    assert pictures_in_segments([picture], missing=tuple(range(7, 18))) == [(7500,), (), (7500,)]


@pytest.mark.parametrize(("length_ms", "overlap_ms"), [(10_000, 2000), (2000, 1000), (2000, 0), (60_000, 30_000)])
@pytest.mark.parametrize("step_ms", [500, 1500, 7000, 61_000])
def test_every_kept_picture_is_found_in_the_segment_of_its_own_time(
    length_ms: int, overlap_ms: int, step_ms: int
) -> None:
    """The rule that no short event may be lost, for the pictures that step 2.10 really chooses."""
    duration_ms = 125_300
    looks = list(range(0, duration_ms, step_ms))
    kept = choose_pictures(looks, set(looks[::3]), duration_ms, SelectionRule())
    pictures = [ShownPicture(picture.time_ms, picture.observed_until_ms) for picture in kept]
    # The worst case: every second counts as missing.
    missing = tuple(range(126))

    contents = fill_segments(split_into_segments(duration_ms, length_ms, overlap_ms), pictures, missing, [], [])

    for content in contents:
        own = {picture.time_ms for picture in pictures if is_inside(picture.time_ms, content.segment)}
        assert own <= set(content.picture_times_ms)


def is_inside(time_ms: int, segment: Segment) -> bool:
    return segment.start_ms <= time_ms < segment.end_ms


def test_spoken_parts_are_joined_in_the_order_of_time() -> None:
    second, first = SpokenPart(3000, 4000, "world"), SpokenPart(1000, 2000, "hello")

    assert transcripts(second, first)[0] == "hello world"


def test_a_line_that_several_pictures_show_is_kept_once_with_its_first_time() -> None:
    pictures = [ShownPicture(0, 1000), ShownPicture(1000, 2000)]
    texts = [text_at(0, "Title", "a"), text_at(1000, "Title", "b", "b")]

    first = fill_segments(SEGMENTS, pictures, (), [], texts)[0]

    assert first.written_lines == (WrittenLine(0, "Title", 0.5), WrittenLine(0, "a", 0.5), WrittenLine(1000, "b", 0.5))
    assert first.written_text == "Title\na\nb"


def test_the_text_of_a_picture_goes_where_the_picture_goes() -> None:
    contents = fill_segments(SEGMENTS, [ShownPicture(500, 9000)], (), [], [text_at(500, "slide")])

    assert [content.written_text for content in contents] == ["slide", "slide", None]
