"""What the pipeline expects from a model, whichever model it is (docs/ARCHITECTURE.md, Section 6.4).

A model gets files and returns evidence. It knows nothing about jobs, the database or search segments.
There is no real model yet: they are chosen in Phase 3. The tests have simulated ones.

If a model fails for a reason that can pass, it has to raise TemporaryProcessingError. The job is then
tried again. OSError and MemoryError count as such reasons too, but many libraries have errors of their
own for a full memory. After any other error than those in app.jobs.errors, the job fails for good.
"""

import hashlib
from dataclasses import dataclass, field
from pathlib import Path
from typing import Protocol


@dataclass(frozen=True)
class ModelIdentity:
    """Saved with every result, so that results of different models are never mixed up."""

    name: str
    version: str
    # Everything else that changes the answers, for example a language or a threshold.
    settings: str
    # True for the made-up models of the tests. It can only be given by its name, so it is easy to find.
    is_simulated: bool = field(kw_only=True)


@dataclass(frozen=True)
class AudioClip:
    """A WAV file, 16 kHz with one channel, and which time of the video it contains.

    The contained time belongs to the clip and not to the batch. So later a clip can begin a little
    before its batch, to give a model some context, without a change for the models.
    """

    file: Path
    start_ms: int
    end_ms: int

    @property
    def length_ms(self) -> int:
        return self.end_ms - self.start_ms


@dataclass(frozen=True)
class SpokenPart:
    """A few spoken words. A model counts the times from the start of the clip."""

    start_ms: int
    end_ms: int
    text: str


@dataclass(frozen=True)
class Picture:
    """A picture of the visual evidence. Within a video, its time is its identity."""

    time_ms: int
    file: Path
    # Of the file, when the picture was collected.
    sha256: str

    def has_changed(self) -> bool:
        """Raises OSError if the file cannot be read."""
        return calculate_sha256(self.file) != self.sha256


@dataclass(frozen=True)
class TextLine:
    text: str
    # From 0 to 1, or None if the model does not say how sure it is.
    confidence: float | None


@dataclass(frozen=True)
class PictureText:
    """The text of one picture. No lines means that the picture was read and has no text."""

    time_ms: int
    lines: tuple[TextLine, ...]


@dataclass(frozen=True)
class PictureVector:
    time_ms: int
    values: tuple[float, ...]


def calculate_sha256(picture: Path) -> str:
    with picture.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


class TextEncoder(Protocol):
    """Turns a text into numbers, so that texts with a similar meaning get similar numbers.

    Some models want a word in front of every text, another one for documents than for questions. An
    adapter adds it, and names it in the settings of the identity. Here are only documents: the texts of
    a video. Questions come with the search, in Phase 3.
    """

    @property
    def identity(self) -> ModelIdentity: ...

    @property
    def dimensions(self) -> int:
        """How many numbers each vector has."""

    def fits(self, text: str) -> bool:
        """Whether the model reads all of the text, together with everything that the adapter adds to it."""

    def encode_documents(self, texts: list[str]) -> list[tuple[float, ...]]:
        """One vector for each text, in the same order. Never leaves out a part of a text."""


class SpeechRecognizer(Protocol):
    @property
    def identity(self) -> ModelIdentity: ...

    def transcribe(self, clip: AudioClip) -> list[SpokenPart]:
        """In the order of time. An empty list if nobody speaks."""


class TextDetector(Protocol):
    @property
    def identity(self) -> ModelIdentity: ...

    def read(self, pictures: list[Picture]) -> list[PictureText]:
        """One answer for each picture, in the same order."""


class ImageEncoder(Protocol):
    @property
    def identity(self) -> ModelIdentity: ...

    @property
    def dimensions(self) -> int:
        """How many numbers each vector has."""

    def encode(self, pictures: list[Picture]) -> list[PictureVector]:
        """One vector for each picture, in the same order."""
