"""Collects the visual evidence of a video, part by part (docs/ARCHITECTURE.md, Section 6.3).

Each part is finished in this order: files under final names first, and then, in one transaction, the
rows that refer to them together with the note that the part is done. So a row never refers to a file
that is missing, and after a crash the work goes on with the first part that is not done.
"""

import hashlib
import logging
import math
from dataclasses import dataclass, replace
from pathlib import Path
from threading import Event

from sqlalchemy.orm import Session, sessionmaker

from app.indexing.evidence_files import EvidenceFiles
from app.indexing.external_program import OutputTooLargeError
from app.indexing.frame_extractor import ExtractionError, FrameExtractor
from app.indexing.frame_selection import ChosenPicture, SelectionRule, choose_pictures
from app.indexing.jpeg import fits_into, read_jpeg_size
from app.indexing.missing_seconds import MAX_MISSING_IN_A_ROW, MAX_MISSING_SHARE, is_too_much_missing
from app.indexing.packet_timeline import PacketTimeline
from app.indexing.video_facts import MAX_DURATION_MS, VideoFacts
from app.indexing.video_files import VIDEO_CHANGED, SourceVideo
from app.indexing.video_probe import VideoProbe
from app.jobs.errors import JobNotRunningError, ProcessingError, TemporaryProcessingError
from app.jobs.index_job import IndexJob
from app.ml.contracts import Picture
from app.repositories.index_job_repository import IndexJobRepository
from app.repositories.visual_evidence_repository import VisualEvidence, VisualEvidenceRepository

logger = logging.getLogger(__name__)

# To be raised whenever the same settings would give other pictures than before. 2: since then every part
# ends with a whole second, ffmpeg begins to read earlier, and the last picture is always included.
ALGORITHM_VERSION = 2
PART_MS = 10 * 60 * 1000
# A video can store pictures in another order than it shows them. H.264 and H.265 allow this over a
# distance of at most 16 pictures.
MAX_REORDERED_PICTURES = 16
# Complete files can state an end that is a little too late, for example 7 ms with Opus sound.
INEXACT_END_MS = 100

NOT_DECODABLE = "Part of the video could not be read."
TOO_LARGE = "The pictures of the video need too much storage."
NOT_STORED = "The pictures of the video could not be stored."
DISK_FULL = "There is not enough free disk space."


@dataclass(frozen=True)
class EvidenceLimits:
    picture_bytes: int = 2_000_000
    # Files that ffmpeg writes for one part, before the choice.
    incoming_bytes: int = 500_000_000
    # Kept pictures: for every hour of video, and at least for one hour.
    bytes_per_hour: int = 500_000_000
    min_free_disk_bytes: int = 5_000_000_000

    def for_video(self, duration_ms: int) -> int:
        return max(self.bytes_per_hour, self.bytes_per_hour * duration_ms // 3_600_000)


@dataclass(frozen=True)
class CollectedPictures:
    # In the order of time.
    pictures: tuple[Picture, ...]
    # Of the times and the content of all pictures, in this order.
    sha256: str


class EvidenceStep:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        files: EvidenceFiles,
        extractor: FrameExtractor,
        probe: VideoProbe,
        rule: SelectionRule,
        limits: EvidenceLimits,
        part_timeout_seconds: float,
    ) -> None:
        self._sessions = sessions
        self._files = files
        self._extractor = extractor
        self._probe = probe
        self._rule = rule
        self._limits = limits
        self._part_timeout_seconds = part_timeout_seconds
        rule_text = f"still={rule.still_ms} moving={rule.moving_ms} after_cut={rule.after_cut_ms}"
        self._settings = f"v{ALGORITHM_VERSION} part={PART_MS} {extractor.description} {rule_text}"

    def run(self, job: IndexJob, source: SourceVideo, facts: VideoFacts, stop_requested: Event) -> IndexJob:
        """Returns the job once the evidence is complete. Otherwise it raises, and never returns a part."""
        video = source.file
        settings = f"{self._settings} file={source.state}"
        try:
            packets = self._scan_packets(video, facts, stop_requested)
            seconds_with_pictures = packets.seconds_with_pictures
            cut_off_seconds = find_cut_off_seconds(packets.end_ms(), facts.duration_ms)
            facts = with_the_last_picture(facts, packets.last_picture_ms)
            job = self._prepare(replace(job, duration_ms=facts.duration_ms), facts, settings)
            while job.evidence_until_ms < facts.duration_ms:
                job = self._finish_part(job, video, facts, seconds_with_pictures, stop_requested)
            missing_seconds = {*job.evidence_missing_seconds, *cut_off_seconds}
            job = replace(job, evidence_missing_seconds=tuple(sorted(missing_seconds)))
            return self._confirm_the_video(job, source, facts, stop_requested)
        except ExtractionError:
            # The video is blamed only if neither of the two disks can be the reason.
            self._check_free_disk()
            self._probe.check_that_the_disk_works(video, stop_requested)
            self._start_anew(job, facts, settings)
            raise ProcessingError(NOT_DECODABLE) from None
        except OutputTooLargeError:
            raise ProcessingError(TOO_LARGE) from None
        except OSError as error:
            raise TemporaryProcessingError(NOT_STORED) from error
        finally:
            self._files.remove_incoming(job.id)

    def collected_pictures(self, job: IndexJob) -> CollectedPictures:
        """Call it after run. The same pictures give the same SHA-256, whichever job collected them."""
        with self._sessions.begin() as session:
            evidence = VisualEvidenceRepository(session).find_all(job.id)
        pictures = self._pictures(job, evidence)
        content = "\n".join(f"{kept.time_ms} {kept.sha256}" for kept in evidence)
        return CollectedPictures(pictures, hashlib.sha256(content.encode()).hexdigest())

    def _pictures(self, job: IndexJob, evidence: list[VisualEvidence]) -> tuple[Picture, ...]:
        return tuple(Picture(kept.time_ms, self._files.path(job.id, kept.time_ms), kept.sha256) for kept in evidence)

    def _prepare(self, job: IndexJob, facts: VideoFacts, settings: str) -> IndexJob:
        """Goes on where an earlier attempt stopped. Starts anew if the settings or the file were different."""
        can_go_on = job.evidence_settings == settings and self._reconcile(job)
        if can_go_on:
            return job
        return self._start_anew(job, facts, settings)

    def _reconcile(self, job: IndexJob) -> bool:
        """Removes files without a row, which an interrupted attempt left.

        False if a file is missing, cannot be read, or is not the picture that was saved.

        The rows are read first, from the database: they alone decide which files belong to the job.
        """
        with self._sessions.begin() as session:
            evidence = VisualEvidenceRepository(session).find_all(job.id)
        saved_times = {kept.time_ms for kept in evidence}
        self._files.remove(job.id, self._files.times(job.id) - saved_times)
        try:
            has_changed = any(picture.has_changed() for picture in self._pictures(job, evidence))
        except OSError:
            # A file is missing, or the disk has a bad place, which would stop every further attempt too.
            has_changed = True
        if has_changed:
            logger.warning("Job %s: a kept picture is not as it was saved, so all are collected again", job.id)
        return not has_changed

    def _start_anew(self, job: IndexJob, facts: VideoFacts, settings: str) -> IndexJob:
        """Removes all evidence of the job.

        The rows go first. If the service stops before the files are gone, _reconcile removes them.
        """
        job = replace(
            job,
            evidence_settings=settings,
            evidence_until_ms=facts.start_ms,
            evidence_missing_seconds=(),
            video_sha256=None,
        )
        with self._sessions.begin() as session:
            VisualEvidenceRepository(session).remove_all(job.id)
            _save_job(session, job)
        self._files.remove(job.id, self._files.times(job.id))
        return job

    def _scan_packets(self, video: Path, facts: VideoFacts, stop_requested: Event) -> PacketTimeline:
        """Also notices a file that was cut off, because it ends before the end it states."""
        try:
            packets = self._probe.scan_packets(video, facts, stop_requested)
            missing_ms = facts.duration_ms - packets.end_ms()
        except ProcessingError:
            raise ExtractionError from None
        # In a short video even a few seconds are a large share.
        accepted_ms = min(MAX_MISSING_IN_A_ROW * 1000, 1000 + MAX_MISSING_SHARE * facts.duration_ms)
        if missing_ms > accepted_ms:
            raise ExtractionError
        return packets

    def _finish_part(
        self,
        job: IndexJob,
        video: Path,
        facts: VideoFacts,
        seconds_with_pictures: set[int],
        stop_requested: Event,
    ) -> IndexJob:
        start_ms = job.evidence_until_ms
        end_ms = _end_of_part(start_ms, facts.duration_ms)
        incoming = self._files.new_incoming_dir(job.id)

        self._check_free_disk()
        different = self._extractor.extract(
            video,
            facts,
            (start_ms, end_ms),
            where_to_begin_reading(start_ms, facts, seconds_with_pictures),
            incoming,
            self._limits.incoming_bytes,
            self._part_timeout_seconds,
            stop_requested,
            self._check_free_disk,
        )
        self._check_free_disk()
        if any(file.stat().st_size > self._limits.picture_bytes for file in different.files.values()):
            raise ProcessingError(TOO_LARGE)
        first_second = start_ms // 1000
        expected = {second for second in seconds_with_pictures if first_second <= second and second * 1000 < end_ms}
        missing = expected - different.seconds_seen
        all_missing = tuple(sorted({*job.evidence_missing_seconds, *missing}))
        # A picture that was seen and not kept, because it showed nothing new, is not missing.
        if is_too_much_missing(missing, expected, job.evidence_missing_seconds):
            raise ExtractionError

        chosen = choose_pictures(list(different.files), different.cuts_ms, end_ms, self._rule)
        evidence = [self._describe(picture, different.files[picture.time_ms]) for picture in chosen]
        self._check_total(job, evidence, facts)

        self._files.publish({picture.time_ms: different.files[picture.time_ms] for picture in chosen}, job.id)
        job = replace(job, evidence_until_ms=end_ms, evidence_missing_seconds=all_missing)
        with self._sessions.begin() as session:
            VisualEvidenceRepository(session).add(job.id, evidence)
            _save_job(session, job)
        logger.info("Job %s: %s pictures kept up to %s ms", job.id, len(evidence), end_ms)
        if missing:
            logger.warning("Job %s: %s seconds could not be seen up to %s ms", job.id, len(missing), end_ms)
        return job

    def _describe(self, picture: ChosenPicture, file: Path) -> VisualEvidence:
        content = file.read_bytes()
        if not fits_into(content, self._extractor.max_side, self._extractor.max_side):
            raise ExtractionError
        width, height = read_jpeg_size(content)
        sha256 = hashlib.sha256(content).hexdigest()
        return VisualEvidence(picture.time_ms, picture.observed_until_ms, width, height, len(content), sha256)

    def _check_free_disk(self) -> None:
        if self._files.free_bytes() < self._limits.min_free_disk_bytes:
            raise TemporaryProcessingError(DISK_FULL)

    def _check_total(self, job: IndexJob, new_evidence: list[VisualEvidence], facts: VideoFacts) -> None:
        with self._sessions.begin() as session:
            saved_bytes = VisualEvidenceRepository(session).total_bytes(job.id)
        new_bytes = sum(picture.size_bytes for picture in new_evidence)
        if saved_bytes + new_bytes > self._limits.for_video(facts.duration_ms):
            self._start_anew(job, facts, job.evidence_settings)
            raise ProcessingError(TOO_LARGE)

    def _confirm_the_video(
        self, job: IndexJob, source: SourceVideo, facts: VideoFacts, stop_requested: Event
    ) -> IndexJob:
        """Reads the whole file once, for two reasons.

        ffmpeg takes a disk that fails for the end of the video, and pictures would be missing. And the
        SHA-256 tells later whether results belong to this video.
        """
        try:
            sha256 = self._probe.calculate_sha256(source.file, stop_requested)
        except TemporaryProcessingError:
            self._start_anew(job, facts, job.evidence_settings)
            raise
        if source.has_changed():
            # The next attempt sees another state of the file, and so it starts anew.
            raise TemporaryProcessingError(VIDEO_CHANGED)
        if job.video_sha256 not in (None, sha256):
            self._start_anew(job, facts, job.evidence_settings)
            raise TemporaryProcessingError(VIDEO_CHANGED)

        job = replace(job, video_sha256=sha256)
        with self._sessions.begin() as session:
            _save_job(session, job)
        return job


def find_cut_off_seconds(end_ms: int, stated_end_ms: int) -> range:
    """The seconds between the last picture or sound in the file and the end that it states.

    A few are accepted, but then it is known that something is missing. The second in which the file ends
    is one of them, because the rest of it is gone.
    """
    if stated_end_ms - end_ms <= INEXACT_END_MS:
        return range(0)
    return range(end_ms // 1000, math.ceil(stated_end_ms / 1000))


def with_the_last_picture(facts: VideoFacts, last_picture_ms: int) -> VideoFacts:
    """Lets the video end after its last picture has appeared.

    The recording of a browser can state as its end the moment in which the last picture appears. Then
    this picture would not belong to the video, and would be lost.
    """
    after_the_last_picture = min(last_picture_ms + 1, MAX_DURATION_MS)
    return replace(facts, duration_ms=max(facts.duration_ms, after_the_last_picture))


def _end_of_part(start_ms: int, duration_ms: int) -> int:
    """Always a whole second, except at the end of the video.

    Otherwise a second could be divided between two parts, and count as missing in the one that has no
    picture of it.
    """
    whole_seconds = (start_ms + PART_MS) // 1000
    return min(whole_seconds * 1000, duration_ms)


def where_to_begin_reading(start_ms: int, facts: VideoFacts, seconds_with_pictures: set[int]) -> int:
    """So far before the part that ffmpeg cannot miss its first pictures.

    ffmpeg can only begin at a key frame, and chooses it by the order in which the pictures are stored. If
    it is told to begin at the part itself, it can choose a key frame inside the part. The distance is
    counted in pictures and not in time, because a still screen can have a minute between two pictures.
    """
    earlier_seconds = sorted(second for second in seconds_with_pictures if second * 1000 < start_ms)
    if len(earlier_seconds) <= MAX_REORDERED_PICTURES:
        return facts.start_ms
    # Each of these seconds has at least one picture.
    first_second = earlier_seconds[-MAX_REORDERED_PICTURES - 1]
    return max(facts.start_ms, first_second * 1000)


def _save_job(session: Session, job: IndexJob) -> None:
    if not IndexJobRepository(session).save_if_running(job):
        raise JobNotRunningError
