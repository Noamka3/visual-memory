"""The real ffmpeg, with made-up videos in which a short tone begins at every whole second.

So it is known when each tone has to be heard. FakeSpeechRecognizer finds the tones again.
"""

import json
import subprocess
import time
from dataclasses import replace
from pathlib import Path
from threading import Event
from uuid import uuid4

import pytest

from app.decoding.decoder import DECODER_CRASHED
from app.indexing import audio_extractor
from app.indexing.audio_extractor import DISK_FULL, SOUND_NOT_DECODABLE, AudioExtractor, ExtractedSound
from app.indexing.evidence_files import EvidenceFiles
from app.indexing.video_facts import VideoFacts
from app.indexing.video_probe import NOT_READABLE_NOW, VideoProbe
from app.jobs.errors import ProcessingError, ProcessingStoppedError, TemporaryProcessingError
from app.ml.contracts import AudioClip
from tests.decoders import a_decoder
from tests.fakes.models import tones_in
from tests.indexing.media import ffmpeg

JOB_ID = uuid4()
MP4 = ["-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac"]
WEBM = ["-c:v", "libvpx", "-c:a", "libopus"]
# The compression of the sound moves the start of a tone a little.
TOLERANCE_MS = 40


def make_video_with_tones(
    path: Path,
    picture_seconds: float = 10,
    sound_seconds: float = 10,
    sound_starts_at: float = 0,
    options: tuple[str, ...] = (),
) -> Path:
    tones = f"aevalsrc='sin(2*PI*1000*t)*lt(mod(t,1),0.2)':s=44100:d={sound_seconds}"
    ffmpeg(
        *["-f", "lavfi", "-i", f"testsrc=size=64x48:rate=10:duration={picture_seconds}"],
        *["-itsoffset", str(sound_starts_at), "-f", "lavfi", "-i", tones],
        *["-map", "0:v", "-map", "1:a", *(MP4 if path.suffix == ".mp4" else WEBM), *options, path],
    )
    return path


def probe() -> VideoProbe:
    return VideoProbe(a_decoder(), 30, 300)


def facts_of(video: Path) -> VideoFacts:
    return probe().read(video, Event())


@pytest.fixture
def root(tmp_path: Path) -> Path:
    return tmp_path / "evidence"


def extractor(
    root: Path, program: str | None = None, timeout_seconds: float = 30, min_free_disk_bytes: int = 0
) -> AudioExtractor:
    return AudioExtractor(a_decoder(ffmpeg=program), EvidenceFiles(root), probe(), timeout_seconds, min_free_disk_bytes)


def listen(root: Path, video: Path, start_ms: int, end_ms: int) -> tuple[ExtractedSound, list[int]]:
    """Returns what was extracted, and when tones begin, in ms of the video."""
    with extractor(root).extract(JOB_ID, video, facts_of(video), start_ms, end_ms, Event()) as sound:
        size_bytes = sound.clip.file.stat().st_size
        samples_bytes = (end_ms - start_ms) * 16 * 2
        assert samples_bytes < size_bytes < samples_bytes + 200, "exactly the length that was asked for"
        return sound, [start_ms + tone_ms for tone_ms, _ in tones_in(sound.clip)]


def assert_tones(heard_ms: list[int], expected_ms: list[int]) -> None:
    assert len(heard_ms) == len(expected_ms), heard_ms
    for heard, expected in zip(heard_ms, expected_ms, strict=True):
        assert abs(heard - expected) <= TOLERANCE_MS, heard_ms


def assert_nothing_left(root: Path) -> None:
    assert [path for path in root.rglob("*") if path.is_file()] == []


def program(tmp_path: Path, script: str) -> str:
    file = tmp_path / "program"
    file.write_text(f"#!/bin/sh\n{script}\n")
    file.chmod(0o755)
    return str(file)


@pytest.mark.parametrize("name", ["video.mp4", "video.webm"])
def test_every_tone_is_heard_at_its_time_in_every_part(tmp_path: Path, root: Path, name: str) -> None:
    video = make_video_with_tones(tmp_path / name)

    assert_tones(listen(root, video, 0, 4000)[1], [0, 1000, 2000, 3000])
    sound, tones_ms = listen(root, video, 4000, 8000)
    assert_tones(tones_ms, [4000, 5000, 6000, 7000])
    assert (sound.has_sound, sound.missing_seconds) == (True, ())
    assert_nothing_left(root)


@pytest.mark.parametrize("name", ["video.mp4", "video.webm"])
def test_sound_that_begins_late_and_ends_early_does_not_move(tmp_path: Path, root: Path, name: str) -> None:
    video = make_video_with_tones(tmp_path / name, sound_seconds=5, sound_starts_at=1.5)

    assert_tones(listen(root, video, 0, 4000)[1], [1500, 2500, 3500])
    assert_tones(listen(root, video, 4000, 8000)[1], [4500, 5500])
    after_the_end, tones_ms = listen(root, video, 8000, 10_000)
    assert (after_the_end.has_sound, after_the_end.missing_seconds, tones_ms) == (False, (), [])


@pytest.mark.parametrize("name", ["video.mp4", "video.webm"])
def test_the_clock_of_a_file_that_starts_late_is_kept(tmp_path: Path, root: Path, name: str) -> None:
    video = make_video_with_tones(tmp_path / name, 6, 6, options=("-output_ts_offset", "7.3"))
    assert facts_of(video).start_ms in range(7270, 7331)

    assert_tones(listen(root, video, facts_of(video).start_ms, 10_000)[1], [7300, 8300, 9300])
    assert_tones(listen(root, video, 10_000, 13_000)[1], [10_300, 11_300, 12_300])


@pytest.mark.parametrize("name", ["video.mp4", "video.webm"])
def test_what_follows_a_gap_does_not_move(tmp_path: Path, root: Path, name: str) -> None:
    without_3_to_6 = ("-af", "aselect='lt(t,3)+gte(t,6)'")
    video = make_video_with_tones(tmp_path / name, options=without_3_to_6)

    sound, tones_ms = listen(root, video, 0, 10_000)
    # A little of the tone at 3 s can belong to the last piece before the gap.
    assert_tones(
        [time_ms for time_ms in tones_ms if not 2900 < time_ms < 3100], [0, 1000, 2000, *range(6000, 10_000, 1000)]
    )
    assert sound.missing_seconds == (), "a gap in the file is not a failure to read it"
    assert listen(root, video, 3500, 5500)[0].has_sound is False


def test_silence_is_sound_and_not_a_gap(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4", options=("-af", "volume=0"))

    sound, tones_ms = listen(root, video, 0, 10_000)

    assert (sound.has_sound, tones_ms) == (True, [])


def test_sound_longer_than_the_picture_is_heard_to_its_end(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4", picture_seconds=3)

    assert_tones(listen(root, video, 5000, 10_000)[1], [5000, 6000, 7000, 8000, 9000])


def damage_sound(video: Path, from_seconds: float, to_seconds: float) -> None:
    """Overwrites the packets of the sound. The file still lists them."""
    command = ["ffprobe", "-v", "error", "-select_streams", "a", "-show_entries", "packet=pos,size,pts_time"]
    answer = subprocess.run([*command, "-of", "json", str(video)], capture_output=True, check=True, timeout=30)
    content = bytearray(video.read_bytes())
    for packet in json.loads(answer.stdout)["packets"]:
        if from_seconds <= float(packet["pts_time"]) < to_seconds:
            position, size = int(packet["pos"]), int(packet["size"])
            content[position : position + size] = b"\xff" * size
    video.write_bytes(content)


def test_a_second_that_cannot_be_decoded_is_reported_and_not_taken_for_silence(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")
    damage_sound(video, 3.9, 5.1)

    sound, tones_ms = listen(root, video, 0, 10_000)

    assert sound.missing_seconds == (4,)
    assert_tones(tones_ms[-4:], [6000, 7000, 8000, 9000])


def test_a_late_start_is_not_taken_for_a_missing_second(tmp_path: Path, root: Path) -> None:
    """The first packet has a time just before 7 s, and what comes out of the decoder one just after it."""
    video = make_video_with_tones(tmp_path / "video.webm", sound_seconds=3, sound_starts_at=7)

    sound, tones_ms = listen(root, video, 4000, 10_000)

    assert sound.missing_seconds == ()
    assert_tones(tones_ms, [7000, 8000, 9000])


def test_sound_whose_kind_changes_is_refused_instead_of_moved(tmp_path: Path, root: Path) -> None:
    pieces = []
    for number, channels in enumerate([1, 2]):
        piece = tmp_path / f"{number}.mp3"
        ffmpeg("-f", "lavfi", "-i", "sine=duration=5", "-ac", channels, "-c:a", "libmp3lame", piece)
        pieces.append(piece.read_bytes())
    both = tmp_path / "both.mp3"
    both.write_bytes(b"".join(pieces))
    video = tmp_path / "video.mp4"
    picture = ["-f", "lavfi", "-i", "testsrc=size=64x48:rate=10:duration=10"]
    ffmpeg(*picture, "-i", both, "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "copy", video)

    with pytest.raises(ProcessingError, match=SOUND_NOT_DECODABLE):
        listen(root, video, 0, 10_000)


def test_sound_that_is_mostly_damaged_is_refused(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")
    damage_sound(video, 2, 8)

    with pytest.raises(ProcessingError, match=SOUND_NOT_DECODABLE):
        listen(root, video, 0, 10_000)
    assert_nothing_left(root)


# --- What can go wrong around it -------------------------------------------------------------------


def extract_with(an_extractor: AudioExtractor, video: Path, stop_requested: Event | None = None) -> None:
    with an_extractor.extract(JOB_ID, video, facts_of(video), 0, 10_000, stop_requested or Event()):
        pass


def test_a_shutdown_ends_ffmpeg_and_removes_the_files(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")
    stop_requested = Event()
    stop_requested.set()
    began = time.monotonic()

    with pytest.raises(ProcessingStoppedError):
        extract_with(extractor(root, program(tmp_path, "exec /bin/sleep 60")), video, stop_requested)

    assert time.monotonic() - began < 5
    assert_nothing_left(root)


def test_a_program_that_hangs_is_ended_after_its_time_limit(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")

    with pytest.raises(ProcessingError, match=SOUND_NOT_DECODABLE):
        extract_with(extractor(root, program(tmp_path, "exec /bin/sleep 60"), timeout_seconds=0.5), video)


def test_a_program_that_the_system_ended_is_a_temporary_problem(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")

    with pytest.raises(TemporaryProcessingError, match=DECODER_CRASHED):
        extract_with(extractor(root, program(tmp_path, "kill -KILL $$")), video)


def test_a_full_disk_is_a_temporary_problem(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")

    with pytest.raises(TemporaryProcessingError, match=DISK_FULL):
        extract_with(extractor(root, min_free_disk_bytes=10**18), video)
    assert_nothing_left(root)


def test_too_large_files_end_the_extraction(tmp_path: Path, root: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")
    only_small_files = replace(audio_extractor.EXPECTED_FILES, max_bytes=1000)
    monkeypatch.setattr(audio_extractor, "EXPECTED_FILES", only_small_files)

    with pytest.raises(ProcessingError, match=SOUND_NOT_DECODABLE):
        extract_with(extractor(root), video)
    assert_nothing_left(root)


def test_a_disk_that_fails_is_not_taken_for_the_end_of_the_video(
    tmp_path: Path, root: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """ffmpeg then reports success, with less than there is. Here the video is really shorter than asked."""
    video = make_video_with_tones(tmp_path / "video.mp4")
    facts = facts_of(video)

    def disk_fails(*_: object) -> None:
        raise TemporaryProcessingError(NOT_READABLE_NOW)

    monkeypatch.setattr(VideoProbe, "check_that_the_disk_works", disk_fails)
    with pytest.raises(TemporaryProcessingError), extractor(root).extract(JOB_ID, video, facts, 0, 20_000, Event()):
        pass

    with extractor(root).extract(JOB_ID, video, facts, 0, 10_000, Event()) as sound:
        assert sound.has_sound, "a video that is read to its end causes no check of the disk"


def test_the_files_are_removed_when_the_model_fails(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")

    with (
        pytest.raises(RuntimeError, match="the model"),
        extractor(root).extract(JOB_ID, video, facts_of(video), 0, 1000, Event()) as sound,
    ):
        assert sound.clip.file.exists()
        raise RuntimeError("the model")
    assert_nothing_left(root)


def test_what_a_killed_service_left_is_removed(tmp_path: Path, root: Path) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4")
    left_over = EvidenceFiles(root).new_incoming_dir(JOB_ID) / "sound.wav"
    left_over.write_bytes(b"old")

    listen(root, video, 0, 1000)

    assert_nothing_left(root)


GOOD_LISTS = "#tb 0: 1/1000\n#tb 1: 1/16000\n0, 0, 0, 1, 6, 0x0\n1, 0, 0, 1024, 6, 0x0\n"


@pytest.mark.parametrize(
    ("file", "content"),
    [
        pytest.param("packets.txt", "0, 0, " + "9" * 5000 + ", 1, 1, 0x0\n", id="a time with 5000 digits"),
        pytest.param("packets.txt", "0, 0, 0, 1, 6, 0x0\n", id="a time without its unit"),
        pytest.param("packets.txt", "#tb 0: 1/0\n0, 0, 0, 1, 6, 0x0\n", id="a unit of zero"),
        pytest.param("sound.wav", "rubbish", id="no sound"),
        pytest.param("sound.wav", "", id="an empty sound"),
    ],
)
def test_rubbish_from_the_decoder_is_not_a_defect_of_the_service(
    tmp_path: Path, root: Path, file: str, content: str
) -> None:
    """A decoder that was taken over can write anything."""
    video = make_video_with_tones(tmp_path / "video.mp4", sound_seconds=1, picture_seconds=1)
    ffmpeg("-f", "lavfi", "-i", "sine=d=1", "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", tmp_path / "good.wav")
    (tmp_path / "bad").write_text(content)
    script = f"""
    /bin/cat {tmp_path}/good.wav > sound.wav
    printf '{GOOD_LISTS}' > packets.txt; printf '{GOOD_LISTS}' > decoded.txt
    /bin/cat {tmp_path}/bad > {file}
    """

    with pytest.raises((ProcessingError, TemporaryProcessingError)):
        extract_with(extractor(root, program(tmp_path, script)), video)
    assert_nothing_left(root)


def test_a_list_that_is_too_long_is_not_read(tmp_path: Path, root: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    video = make_video_with_tones(tmp_path / "video.mp4", sound_seconds=1, picture_seconds=1)
    monkeypatch.setattr(audio_extractor, "MAX_LIST_BYTES", 100)

    with pytest.raises(ProcessingError, match=SOUND_NOT_DECODABLE):
        extract_with(extractor(root), video)


@pytest.mark.parametrize("options", [["-ac", "2"], ["-ar", "8000"], ["-c:a", "pcm_u8"]])
def test_sound_of_another_kind_than_asked_for_is_refused(tmp_path: Path, options: list[str]) -> None:
    as_asked = ["-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le"]
    ffmpeg("-f", "lavfi", "-i", "sine=d=1", *as_asked, *options, tmp_path / "sound.wav")

    with pytest.raises(TemporaryProcessingError):
        audio_extractor._check_length(AudioClip(tmp_path / "sound.wav", 0, 1000))
