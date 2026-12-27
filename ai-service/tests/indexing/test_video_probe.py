"""VideoProbe with the real ffprobe and small real files."""

from pathlib import Path
from threading import Event

import pytest

from app.indexing.external_program import find_required_program
from app.indexing.video_facts import AudioTrack, SubtitleTrack, VideoFacts
from app.indexing.video_probe import DAMAGED, VideoProbe
from app.jobs.errors import ProcessingError
from tests.indexing.media import (
    H264_AND_AAC,
    PICTURE,
    SOUND,
    ffmpeg,
    make_silent_video,
    make_video,
    make_webm_without_duration,
)

NO_VIDEO = "This file contains no video."


def read(video: Path) -> VideoFacts:
    return VideoProbe(find_required_program("ffprobe"), 30, 300).read(video, Event())


def refusal(video: Path) -> str:
    with pytest.raises(ProcessingError) as failure:
        read(video)
    return str(failure.value)


def test_an_ordinary_video(tmp_path: Path) -> None:
    facts = read(make_video(tmp_path / "video.mp4", "-metadata:s:a:0", "language=eng"))

    assert facts.duration_ms == pytest.approx(2000, abs=100)
    assert (facts.width, facts.height, facts.rotation) == (64, 48, 0)
    assert (facts.average_frame_rate, facts.nominal_frame_rate) == (10, 10)
    assert facts.codec == "h264"
    assert facts.audio_tracks == (AudioTrack(codec="aac", channels=1, language="eng"),)
    assert facts.subtitle_tracks == ()


def test_a_silent_video_is_valid(tmp_path: Path) -> None:
    facts = read(make_silent_video(tmp_path / "silent.mp4"))

    assert not facts.has_audio
    assert facts.duration_ms == 2000


def test_a_rotated_video_has_the_size_that_the_viewer_sees(tmp_path: Path) -> None:
    upright = make_video(tmp_path / "video.mp4")
    ffmpeg("-display_rotation", "90", "-i", upright, "-c", "copy", tmp_path / "rotated.mp4")

    facts = read(tmp_path / "rotated.mp4")

    assert facts.rotation in (90, 270)
    assert (facts.width, facts.height) == (48, 64)


def test_embedded_subtitles_are_reported(tmp_path: Path) -> None:
    (tmp_path / "text.srt").write_text("1\n00:00:00,000 --> 00:00:01,000\nhello\n")
    video = make_video(tmp_path / "video.mp4")
    subtitles = ["-c:s", "mov_text", "-metadata:s:s:0", "language=heb"]
    ffmpeg(
        "-i", video, "-i", tmp_path / "text.srt", "-map", "0", "-map", "1", "-c", "copy", *subtitles, tmp_path / "s.mp4"
    )

    assert read(tmp_path / "s.mp4").subtitle_tracks == (SubtitleTrack(codec="mov_text", language="heb"),)


def test_a_file_with_sound_only_is_refused(tmp_path: Path) -> None:
    ffmpeg(*SOUND, "-c:a", "aac", tmp_path / "sound.mp4")

    assert refusal(tmp_path / "sound.mp4") == NO_VIDEO


def test_a_song_with_a_cover_picture_is_not_a_video(tmp_path: Path) -> None:
    cover = ["-map", "0:a", "-map", "1:v", "-frames:v", "1", "-c:a", "aac", "-c:v", "mjpeg", "-pix_fmt", "yuvj420p"]
    ffmpeg(*SOUND, *PICTURE, *cover, "-disposition:v", "attached_pic", tmp_path / "song.mp4")

    assert refusal(tmp_path / "song.mp4") == NO_VIDEO


def test_a_file_that_was_cut_off_is_refused(tmp_path: Path) -> None:
    video = make_video(tmp_path / "video.mp4")
    (tmp_path / "cut.mp4").write_bytes(video.read_bytes()[: video.stat().st_size // 2])

    assert refusal(tmp_path / "cut.mp4") == DAMAGED


def test_only_the_beginning_of_a_video_is_not_enough(tmp_path: Path) -> None:
    """The backend accepts this file, because it looks only at the beginning."""
    video = make_video(tmp_path / "video.mp4")
    (tmp_path / "header.mp4").write_bytes(video.read_bytes()[:40] + bytes(50_000))

    assert refusal(tmp_path / "header.mp4") == DAMAGED


def test_damage_in_the_middle_is_not_noticed(tmp_path: Path) -> None:
    """A known limit: reading the facts does not decode the video. This test records it."""
    content = bytearray(make_video(tmp_path / "video.mp4").read_bytes())
    content[3000:6000] = b"\xff" * 3000
    (tmp_path / "damaged.mp4").write_bytes(content)

    assert read(tmp_path / "damaged.mp4").codec == "h264"


def test_a_list_that_points_to_another_file_is_not_followed(tmp_path: Path) -> None:
    other = make_video(tmp_path / "other.mp4")
    playlists = {
        "hls.mp4": f"#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2,\nfile://{other}\n#EXT-X-ENDLIST\n",
        "concat.mp4": f"ffconcat version 1.0\nfile '{other}'\n",
    }
    for name, content in playlists.items():
        (tmp_path / name).write_text(content)

        assert refusal(tmp_path / name) == DAMAGED


def test_a_supported_name_does_not_make_another_format_acceptable(tmp_path: Path) -> None:
    ffmpeg(*PICTURE, "-c:v", "mpeg4", "-f", "avi", tmp_path / "really_avi.mp4")

    assert refusal(tmp_path / "really_avi.mp4") == DAMAGED


def test_a_webm_without_a_stated_duration_is_scanned(tmp_path: Path) -> None:
    facts = read(make_webm_without_duration(tmp_path / "recording.webm"))

    assert facts.duration_ms == pytest.approx(2000, abs=100)
    assert facts.codec == "vp8"


def test_a_picture_that_is_too_large_is_refused(tmp_path: Path) -> None:
    ffmpeg("-f", "lavfi", "-i", "color=size=8208x16:rate=1:duration=1", "-c:v", "libx264", tmp_path / "wide.mp4")

    assert "too large" in refusal(tmp_path / "wide.mp4")


def test_a_file_name_is_never_read_as_an_option_or_a_command(tmp_path: Path) -> None:
    video = make_video(tmp_path / "video.mp4")
    strange = video.rename(tmp_path / "-i $(touch pwned) %d 'x'.mp4")

    assert read(strange).codec == "h264"
    assert not Path("pwned").exists()


def test_two_sound_tracks_are_both_reported(tmp_path: Path) -> None:
    ffmpeg(*PICTURE, *SOUND, *SOUND, "-map", "0", "-map", "1", "-map", "2", *H264_AND_AAC, tmp_path / "two.mp4")

    assert len(read(tmp_path / "two.mp4").audio_tracks) == 2
