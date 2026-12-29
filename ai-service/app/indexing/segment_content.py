"""Decides which evidence belongs to which segment (docs/ARCHITECTURE.md, Section 6.5).

Nothing here knows the database or a model, so the rules can be read and tested on their own.
"""

from bisect import bisect_left, bisect_right
from collections.abc import Sequence
from dataclasses import dataclass

from app.indexing.segmentation import Segment
from app.indexing.text_preparation import prepare_text
from app.ml.contracts import PictureText, SpokenPart


@dataclass(frozen=True)
class ShownPicture:
    """A picture of the visual evidence, and until when the video still looked like it."""

    time_ms: int
    observed_until_ms: int


@dataclass(frozen=True)
class WrittenLine:
    # Of the picture. It can be before the segment, if the picture was still shown in it.
    time_ms: int
    text: str
    confidence: float | None


@dataclass(frozen=True)
class SegmentContent:
    segment: Segment
    # None if nothing was said.
    transcript: str | None
    # Without repetitions, in the order in which they appeared.
    written_lines: tuple[WrittenLine, ...]
    picture_times_ms: tuple[int, ...]

    @property
    def written_text(self) -> str | None:
        return "\n".join(line.text for line in self.written_lines) or None

    @property
    def transcript_sha256(self) -> str | None:
        """Finds the vector of the transcript."""
        return None if self.transcript is None else prepare_text(self.transcript).sha256

    @property
    def written_text_sha256(self) -> str | None:
        """Finds the vector of the written text."""
        return None if self.written_text is None else prepare_text(self.written_text).sha256


def fill_segments(
    segments: Sequence[Segment],
    pictures: Sequence[ShownPicture],
    missing_seconds: Sequence[int],
    spoken_parts: Sequence[SpokenPart],
    picture_texts: Sequence[PictureText],
) -> list[SegmentContent]:
    """Gives each piece of evidence to every segment it overlaps, however short the overlap is.

    So a slide that stays belongs to all segments in which it was shown, although it was kept only
    once. segments are those of split_into_segments; pictures and picture_texts are in the order of time.
    """
    spoken_in = _spoken_texts_by_segment(segments, spoken_parts)
    times_in = _picture_times_by_segment(segments, pictures, set(missing_seconds))
    text_at = {text.time_ms: text for text in picture_texts}

    contents = []
    for number, segment in enumerate(segments):
        transcript = " ".join(spoken_in[number]) or None
        shown_texts = [text_at[time_ms] for time_ms in times_in[number] if time_ms in text_at]
        contents.append(SegmentContent(segment, transcript, _different_lines(shown_texts), tuple(times_in[number])))
    return contents


def _spoken_texts_by_segment(segments: Sequence[Segment], spoken_parts: Sequence[SpokenPart]) -> list[list[str]]:
    texts: list[list[str]] = [[] for _ in segments]
    for part in sorted(spoken_parts, key=lambda part: part.start_ms):
        for number in _segments_during(segments, part.start_ms, part.end_ms):
            texts[number].append(part.text)
    return texts


def _picture_times_by_segment(
    segments: Sequence[Segment], pictures: Sequence[ShownPicture], missing_seconds: set[int]
) -> list[list[int]]:
    times: list[list[int]] = [[] for _ in segments]
    for picture in pictures:
        for number in _segments_during(segments, picture.time_ms, picture.observed_until_ms):
            if _was_seen_in(picture, segments[number], missing_seconds):
                times[number].append(picture.time_ms)
    return times


def _segments_during(segments: Sequence[Segment], start_ms: int, end_ms: int) -> range:
    """The numbers of all segments that overlap this time. They are neighbours, so two searches find them."""
    first = bisect_right(segments, start_ms, key=lambda segment: segment.end_ms)
    after_last = bisect_left(segments, end_ms, key=lambda segment: segment.start_ms)
    return range(first, after_last)


def _was_seen_in(picture: ShownPicture, segment: Segment, missing_seconds: set[int]) -> bool:
    """False if every second of the overlap is missing: then nobody knows what was shown there.

    The second in which the picture was taken always counts as seen, also if it is listed as missing.
    Evidence of version 1 can have this, where two parts of it met in the middle of a second.
    """
    own_second = picture.time_ms // 1000
    start_ms = max(picture.time_ms, segment.start_ms)
    end_ms = min(picture.observed_until_ms, segment.end_ms)
    seconds = range(start_ms // 1000, (end_ms - 1) // 1000 + 1)
    return any(second == own_second or second not in missing_seconds for second in seconds)


def _different_lines(texts: Sequence[PictureText]) -> tuple[WrittenLine, ...]:
    """A slide keeps most of its lines from one picture to the next. Each one is kept once."""
    first_of_each: dict[str, WrittenLine] = {}
    for picture_text in texts:
        for line in picture_text.lines:
            if line.text not in first_of_each:
                first_of_each[line.text] = WrittenLine(picture_text.time_ms, line.text, line.confidence)
    return tuple(first_of_each.values())
