"""How much of a video may be unreadable before its evidence counts as unusable.

A second is missing if the file has a picture or sound in it, and ffmpeg could not decode it. This
share of a part may be missing, and one more second for rounding, but never so many in a row.
"""

MAX_MISSING_SHARE = 0.05
MAX_MISSING_IN_A_ROW = 5


def is_too_much_missing(missing: set[int], expected: set[int], also_missing_before: tuple[int, ...] = ()) -> bool:
    """also_missing_before: the missing seconds of earlier parts, because a gap can cross a border."""
    is_too_large_a_share = len(missing) > 1 + MAX_MISSING_SHARE * len(expected)
    return is_too_large_a_share or has_too_long_gap({*also_missing_before, *missing})


def has_too_long_gap(missing: set[int]) -> bool:
    return longest_run(sorted(missing)) > MAX_MISSING_IN_A_ROW


def longest_run(seconds: list[int]) -> int:
    """How many of the seconds, which are in order, follow each other without a gap."""
    longest = current = 0
    for number, second in enumerate(seconds):
        follows = number > 0 and second == seconds[number - 1] + 1
        current = current + 1 if follows else 1
        longest = max(longest, current)
    return longest
