import pytest

from app.indexing.missing_seconds import is_too_much_missing, longest_run


@pytest.mark.parametrize(
    ("seconds", "expected"), [([], 0), ([4], 1), ([1, 2, 3], 3), ([1, 3, 5], 1), ([1, 2, 5, 6, 7, 9], 3)]
)
def test_longest_run(seconds: list[int], expected: int) -> None:
    assert longest_run(seconds) == expected


def test_a_few_seconds_may_be_missing_and_a_large_share_not() -> None:
    ten_minutes = set(range(600))
    every_twentieth = set(range(0, 600, 20))
    assert not is_too_much_missing(set(), ten_minutes)
    assert not is_too_much_missing(every_twentieth | {1}, ten_minutes), "30 seconds are 5%, and one more"
    assert is_too_much_missing(every_twentieth | {1, 3}, ten_minutes)


def test_five_seconds_in_a_row_may_be_missing_and_six_not() -> None:
    ten_minutes = set(range(600))
    assert not is_too_much_missing({10, 11, 12, 13, 14}, ten_minutes)
    assert is_too_much_missing({10, 11, 12, 13, 14, 15}, ten_minutes)


def test_a_gap_is_seen_across_the_border_of_two_parts() -> None:
    second_part = set(range(600, 1200))
    assert not is_too_much_missing({600, 601, 602}, second_part, also_missing_before=(598, 599))
    assert is_too_much_missing({600, 601, 602}, second_part, also_missing_before=(597, 598, 599))
