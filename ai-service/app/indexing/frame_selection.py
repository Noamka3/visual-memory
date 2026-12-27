"""Decides which pictures of a video are worth keeping (docs/ARCHITECTURE.md, Section 6.3).

ffmpeg looks at the video twice a second and reports the pictures that differ from the one before.
In a lecture these are few, and all are kept. In a film nearly every look differs, so there only
some are kept: enough to have one every two seconds, and one right after every cut.
"""

from dataclasses import dataclass


@dataclass(frozen=True)
class ChosenPicture:
    time_ms: int
    # No difference was seen until this time. It is inferred from looks half a second apart, and is no
    # proof that nothing changed in between.
    observed_until_ms: int


@dataclass(frozen=True)
class SelectionRule:
    # A picture that stays for this long is always kept: something was shown, and not only passed by.
    still_ms: int = 1000
    # While things move, one picture is kept in this time.
    moving_ms: int = 2000
    # Right after a cut a picture is kept at once, unless the last one is as close as this.
    after_cut_ms: int = 500


def choose_pictures(
    different_ms: list[int], cuts_ms: set[int], end_ms: int, rule: SelectionRule
) -> list[ChosenPicture]:
    """different_ms are the times of the pictures that differ, in order; end_ms is the end of this part.

    The first and the last one are always kept, so that nothing is lost between two parts of a video.
    """
    chosen: list[ChosenPicture] = []
    for number, time_ms in enumerate(different_ms):
        is_last = number == len(different_ms) - 1
        next_ms = end_ms if is_last else different_ms[number + 1]
        since_last_kept_ms = time_ms - chosen[-1].time_ms if chosen else None

        is_first = since_last_kept_ms is None
        stays = next_ms - time_ms >= rule.still_ms
        is_due = not is_first and since_last_kept_ms >= rule.moving_ms
        is_after_cut = not is_first and time_ms in cuts_ms and since_last_kept_ms >= rule.after_cut_ms
        if is_first or is_last or stays or is_due or is_after_cut:
            chosen.append(ChosenPicture(time_ms, next_ms))
    return chosen
