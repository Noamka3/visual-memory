"""FfprobeRefusals with the lines that ffprobe writes, and with lines that only look like them."""

import tracemalloc

import pytest

from app.indexing.ffprobe_refusals import FfprobeRefusals
from app.indexing.media_commands import FFPROBE_DECODERS, MAX_DECODED_PIXELS, MAX_LISTED_STREAMS

OUR_LIST = ",".join(FFPROBE_DECODERS)
REFUSED_DECODER = f"[magicyuv @ 0x9fd010380] Codec (magicyuv) not on whitelist '{OUR_LIST}'\n".encode()
TOO_MANY_STREAMS = (
    f"[mov,mp4,m4a,3gp,3g2,mj2 @ 0xaaab] Number of streams exceeds max_streams parameter ({MAX_LISTED_STREAMS}), "
    "see the documentation if you wish to increase it\n"
).encode()
TOO_LARGE = (
    f"[h264 @ 0x9fd] [IMGUTILS @ 0x16f] Picture size 8704x4352 exceeds specified max pixel count {MAX_DECODED_PIXELS}, "
    "see the documentation if you wish to increase it\n"
).encode()


def refusals_in(*pieces: bytes) -> tuple[bool, bool, bool]:
    refusals = FfprobeRefusals()
    for piece in pieces:
        refusals.add(piece)
    return refusals.decoder_was_refused, refusals.picture_is_too_large, refusals.has_too_many_streams


def test_the_refusals_are_told_apart() -> None:
    assert refusals_in() == (False, False, False)
    assert refusals_in(REFUSED_DECODER) == (True, False, False)
    assert refusals_in(TOO_LARGE) == (False, True, False)
    assert refusals_in(TOO_MANY_STREAMS) == (False, False, True)


def test_a_line_is_found_among_others_and_wherever_the_pieces_are_cut() -> None:
    text = b"[h264 @ 0x1] error while decoding MB 1 2\n" + REFUSED_DECODER + b"    Last message repeated 1 times\n"

    for cut in range(len(text)):
        assert refusals_in(text[:cut], text[cut:]) == (True, False, False)
    assert refusals_in(*[bytes([byte]) for byte in text]) == (True, False, False)


@pytest.mark.parametrize(
    "line",
    [
        b"Codec (magicyuv) not on whitelist\n",
        b"[magicyuv @ 0x1] Codec (magicyuv) not on whitelist 'h264,aac'\n",
        b"title: " + REFUSED_DECODER,
        REFUSED_DECODER.replace(b"\n", b" and more\n"),
        REFUSED_DECODER.replace(b"(magicyuv)", b"(two words)"),
        REFUSED_DECODER.rstrip(b"\n"),
        TOO_MANY_STREAMS.replace(b"(17)", b"(1000)"),
        b"Number of streams exceeds max_streams parameter\n",
        TOO_LARGE.replace(str(MAX_DECODED_PIXELS).encode(), b"1000"),
        TOO_LARGE.replace(b"8704x4352", b"large"),
        b"title: " + TOO_LARGE,
    ],
    ids=[
        *["only the words", "another list", "text before it", "text after it", "no name", "cut off"],
        *["another number of streams", "only the words about streams"],
        *["another size", "no size", "text before the size"],
    ],
)
def test_a_text_from_the_file_that_looks_similar_does_not_count(line: bytes) -> None:
    assert refusals_in(line) == (False, False, False)


def test_a_line_without_an_end_is_not_collected() -> None:
    refusals = FfprobeRefusals()
    piece = b"x" * 65_536
    tracemalloc.start()

    for _ in range(1000):
        refusals.add(piece)

    kept_bytes, _ = tracemalloc.get_traced_memory()
    tracemalloc.stop()
    assert kept_bytes < 10_000
    refusals.add(REFUSED_DECODER)
    assert not refusals.decoder_was_refused, "this is still the end of the long line"
    refusals.add(REFUSED_DECODER)
    assert refusals.decoder_was_refused
