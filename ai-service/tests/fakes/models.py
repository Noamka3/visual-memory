"""Simulated models. They follow the contracts of app.ml.contracts, and understand nothing.

The same input always gives the same answer. Every text says that it is simulated.
"""

import array
import hashlib
import wave
from collections.abc import Callable

from app.ml.contracts import (
    AudioClip,
    ModelIdentity,
    Picture,
    PictureText,
    PictureVector,
    SpokenPart,
    TextLine,
)

LOUD = 3000
# A tone is not over at every zero of its wave, only after this many quiet samples (50 ms).
QUIET_SAMPLES = 800


def simulated(name: str, version: str = "1") -> ModelIdentity:
    return ModelIdentity(name, version, settings="", is_simulated=True)


def do_nothing(call_number: int) -> None:
    pass


class FakeSpeechRecognizer:
    """Takes every tone for a spoken part. So a test that knows when a tone sounds can check the times."""

    def __init__(self, version: str = "1", before_call: Callable[[int], None] = do_nothing) -> None:
        self.identity = simulated("fake-speech", version)
        self.clips: list[AudioClip] = []
        self._before_call = before_call

    def transcribe(self, clip: AudioClip) -> list[SpokenPart]:
        self.clips.append(clip)
        self._before_call(len(self.clips))
        return [SpokenPart(start_ms, end_ms, "[simulated speech]") for start_ms, end_ms in tones_in(clip)]


class FakeTextDetector:
    def __init__(self, version: str = "1", before_call: Callable[[int], None] = do_nothing) -> None:
        self.identity = simulated("fake-text", version)
        self.calls: list[list[int]] = []
        self._before_call = before_call

    def read(self, pictures: list[Picture]) -> list[PictureText]:
        self.calls.append([picture.time_ms for picture in pictures])
        self._before_call(len(self.calls))
        return [
            PictureText(picture.time_ms, (TextLine(f"[simulated text at {picture.time_ms}]", 0.9),))
            for picture in pictures
        ]


class FakeImageEncoder:
    """The numbers come from the bytes of the picture, so equal pictures have equal vectors."""

    def __init__(
        self, version: str = "1", dimensions: int = 8, before_call: Callable[[int], None] = do_nothing
    ) -> None:
        self.identity = simulated("fake-vectors", version)
        self.dimensions = dimensions
        self.calls: list[list[int]] = []
        self._before_call = before_call

    def encode(self, pictures: list[Picture]) -> list[PictureVector]:
        self.calls.append([picture.time_ms for picture in pictures])
        self._before_call(len(self.calls))
        return [PictureVector(picture.time_ms, self._vector_of(picture.file.read_bytes())) for picture in pictures]

    def _vector_of(self, content: bytes) -> tuple[float, ...]:
        digest = hashlib.sha256(content).digest()
        return tuple((digest[number % len(digest)] + 1) / 256 for number in range(self.dimensions))


class FakeTextEncoder:
    """The numbers come from the text, so equal texts have equal vectors. Reads at most max_characters."""

    def __init__(
        self,
        version: str = "1",
        dimensions: int = 8,
        max_characters: int = 2000,
        before_call: Callable[[int], None] = do_nothing,
    ) -> None:
        self.identity = simulated("fake-text-vectors", version)
        self.dimensions = dimensions
        self.calls: list[list[str]] = []
        self._max_characters = max_characters
        self._before_call = before_call

    def fits(self, text: str) -> bool:
        return len(text) <= self._max_characters

    def encode_documents(self, texts: list[str]) -> list[tuple[float, ...]]:
        assert all(self.fits(text) for text in texts), "the contract: every text was asked for before"
        self.calls.append(texts)
        self._before_call(len(self.calls))
        return [self.vector_of(text) for text in texts]

    def vector_of(self, text: str) -> tuple[float, ...]:
        digest = hashlib.sha256(text.encode()).digest()
        return tuple((digest[number % len(digest)] + 1) / 256 for number in range(self.dimensions))


def tones_in(clip: AudioClip) -> list[tuple[int, int]]:
    """Start and end of every loud stretch, in ms from the start of the clip."""
    with wave.open(str(clip.file)) as sound:
        assert (sound.getframerate(), sound.getnchannels(), sound.getsampwidth()) == (16_000, 1, 2)
        samples = array.array("h", sound.readframes(sound.getnframes()))
    loud = [number for number, value in enumerate(samples) if abs(value) > LOUD]
    tones: list[tuple[int, int]] = []
    first = previous = None
    for number in loud:
        if first is None:
            first = number
        elif number - previous > QUIET_SAMPLES:
            tones.append((first // 16, previous // 16 + 1))
            first = number
        previous = number
    if first is not None:
        tones.append((first // 16, previous // 16 + 1))
    return tones
