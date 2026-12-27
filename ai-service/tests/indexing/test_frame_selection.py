import pytest

from app.indexing.frame_selection import SelectionRule, choose_pictures

RULE = SelectionRule(still_ms=1000, moving_ms=2000, after_cut_ms=500)


def kept(different_ms: list[int], end_ms: int, cuts_ms: set[int] = frozenset()) -> list[int]:
    return [picture.time_ms for picture in choose_pictures(different_ms, set(cuts_ms), end_ms, RULE)]


def test_every_picture_that_stays_is_kept() -> None:
    assert kept([0, 3000, 4000, 5000], end_ms=10_000) == [0, 3000, 4000, 5000]


def test_while_everything_moves_one_picture_in_two_seconds_is_kept() -> None:
    assert kept(list(range(0, 10_000, 500)), end_ms=10_000) == [0, 2000, 4000, 6000, 8000, 9500]


def test_the_state_after_a_movement_is_kept_even_if_the_last_picture_is_recent() -> None:
    """Something is drawn for one second and then stays. The finished drawing must not be lost."""
    assert kept([0, 5000, 5500, 6000], end_ms=60_000) == [0, 5000, 6000]


def test_a_picture_that_appears_for_half_a_second_after_a_quiet_time_is_kept() -> None:
    assert 5000 in kept([0, 5000, 5500], end_ms=60_000)


def test_right_after_a_cut_a_picture_is_kept_at_once() -> None:
    moving = list(range(0, 10_000, 500))

    assert 2500 in kept(moving, end_ms=10_000, cuts_ms={2500})
    assert 2500 not in kept(moving, end_ms=10_000)


def test_many_cuts_in_a_row_keep_at_most_two_pictures_in_a_second() -> None:
    every_quarter = list(range(0, 4000, 250))

    assert kept(every_quarter, end_ms=4000, cuts_ms=set(every_quarter)) == [*range(0, 4000, 500), 3750]


def test_the_first_and_the_last_picture_of_a_part_are_always_kept() -> None:
    assert kept([100, 600, 1100], end_ms=1200) == [100, 1100]


@pytest.mark.parametrize("different_ms", [[], [700]])
def test_parts_with_no_or_one_picture(different_ms: list[int]) -> None:
    assert kept(different_ms, end_ms=1000) == different_ms


def test_a_picture_is_valid_until_the_next_difference_and_not_until_the_next_kept_one() -> None:
    chosen = choose_pictures([0, 500, 1000, 1500, 2000], set(), 9000, RULE)

    assert [(picture.time_ms, picture.observed_until_ms) for picture in chosen] == [(0, 500), (2000, 9000)]
