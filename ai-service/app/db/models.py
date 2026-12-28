"""The tables of the retrieval schema, as Python classes.

The migrations in alembic/versions create the tables and are the only place for the CHECK rules.
`alembic check` compares columns, indexes and unique constraints here with the database.
"""

from datetime import datetime
from typing import Any
from uuid import UUID

from pgvector.sqlalchemy import Vector
from sqlalchemy import (
    BigInteger,
    Computed,
    DateTime,
    ForeignKey,
    ForeignKeyConstraint,
    Identity,
    Index,
    Integer,
    Text,
    UniqueConstraint,
)
from sqlalchemy.dialects.postgresql import ARRAY, JSONB, TSVECTOR
from sqlalchemy.orm import Mapped, mapped_column

from app.db.base import Base


class IndexJobRow(Base):
    """One request from the backend to process a video."""

    __tablename__ = "index_jobs"
    __table_args__ = (Index("index_jobs_status_created_at_idx", "status", "created_at"),)

    id: Mapped[UUID] = mapped_column(primary_key=True)
    video_id: Mapped[UUID]
    storage_key: Mapped[str] = mapped_column(Text)
    status: Mapped[str] = mapped_column(Text)
    current_step: Mapped[str | None] = mapped_column(Text)
    attempts: Mapped[int] = mapped_column(server_default="0")
    started_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    error_message: Mapped[str | None] = mapped_column(Text)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    duration_ms: Mapped[int | None]
    retry_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    evidence_settings: Mapped[str | None] = mapped_column(Text)
    evidence_until_ms: Mapped[int | None]
    evidence_missing_seconds: Mapped[list[int]] = mapped_column(ARRAY(Integer), server_default="{}")
    attempts_without_progress: Mapped[int] = mapped_column(server_default="0")
    video_sha256: Mapped[str | None] = mapped_column(Text)


class ThumbnailRow(Base):
    """The chosen picture of a job's video, as a JPEG."""

    __tablename__ = "thumbnails"

    job_id: Mapped[UUID] = mapped_column(
        ForeignKey("retrieval.index_jobs.id", name="thumbnails_job_id_fkey", ondelete="CASCADE"), primary_key=True
    )
    jpeg: Mapped[bytes]


class VisualEvidenceRow(Base):
    """One kept picture of a job's video. The picture itself is a file."""

    __tablename__ = "visual_evidence"

    job_id: Mapped[UUID] = mapped_column(
        ForeignKey("retrieval.index_jobs.id", name="visual_evidence_job_id_fkey", ondelete="CASCADE"), primary_key=True
    )
    time_ms: Mapped[int] = mapped_column(primary_key=True)
    observed_until_ms: Mapped[int]
    width: Mapped[int]
    height: Mapped[int]
    size_bytes: Mapped[int]
    sha256: Mapped[str | None] = mapped_column(Text)


class AnalysisRunRow(Base):
    """One model on one video. The columns from video_id to dimensions are its identity."""

    __tablename__ = "analysis_runs"
    __table_args__ = (
        UniqueConstraint(
            *("video_id", "kind", "sound_track", "source", "model_name", "model_version", "model_settings"),
            *("is_simulated", "method", "dimensions"),
            name="analysis_runs_identity_key",
            postgresql_nulls_not_distinct=True,
        ),
        UniqueConstraint("id", "dimensions", name="analysis_runs_id_dimensions_key"),
        UniqueConstraint("id", "kind", "sound_track", name="analysis_runs_id_kind_sound_track_key"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(always=True), primary_key=True)
    video_id: Mapped[UUID]
    kind: Mapped[str] = mapped_column(Text)
    sound_track: Mapped[int]
    source: Mapped[str] = mapped_column(Text)
    model_name: Mapped[str] = mapped_column(Text)
    model_version: Mapped[str] = mapped_column(Text)
    model_settings: Mapped[str] = mapped_column(Text)
    is_simulated: Mapped[bool]
    method: Mapped[str] = mapped_column(Text)
    dimensions: Mapped[int | None]
    batch_count: Mapped[int]
    batches_done: Mapped[int] = mapped_column(server_default="0")
    missing_seconds: Mapped[list[int]] = mapped_column(ARRAY(Integer), server_default="{}")


class SpokenPartRow(Base):
    __tablename__ = "spoken_parts"
    __table_args__ = (Index("spoken_parts_run_id_start_ms_idx", "run_id", "start_ms"),)

    run_id: Mapped[int] = mapped_column(
        ForeignKey("retrieval.analysis_runs.id", name="spoken_parts_run_id_fkey", ondelete="CASCADE"), primary_key=True
    )
    batch_number: Mapped[int] = mapped_column(primary_key=True)
    position: Mapped[int] = mapped_column(primary_key=True)
    start_ms: Mapped[int]
    end_ms: Mapped[int]
    text: Mapped[str] = mapped_column(Text)


class PictureTextRow(Base):
    __tablename__ = "picture_texts"

    run_id: Mapped[int] = mapped_column(
        ForeignKey("retrieval.analysis_runs.id", name="picture_texts_run_id_fkey", ondelete="CASCADE"),
        primary_key=True,
    )
    time_ms: Mapped[int] = mapped_column(primary_key=True)
    lines: Mapped[Any] = mapped_column(JSONB)


class PictureVectorRow(Base):
    __tablename__ = "picture_vectors"
    __table_args__ = (
        ForeignKeyConstraint(
            ["run_id", "dimensions"],
            ["retrieval.analysis_runs.id", "retrieval.analysis_runs.dimensions"],
            name="picture_vectors_run_id_dimensions_fkey",
            ondelete="CASCADE",
        ),
    )

    run_id: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    time_ms: Mapped[int] = mapped_column(primary_key=True)
    dimensions: Mapped[int]
    embedding: Mapped[Any] = mapped_column(Vector)


class JobAnalysisRow(Base):
    """What became of one kind of analysis in one job, and which run it used."""

    __tablename__ = "job_analyses"
    __table_args__ = (
        ForeignKeyConstraint(
            ["run_id", "kind", "sound_track"],
            [f"retrieval.analysis_runs.{column}" for column in ("id", "kind", "sound_track")],
            name="job_analyses_run_id_fkey",
        ),
        Index("job_analyses_run_id_idx", "run_id"),
    )

    job_id: Mapped[UUID] = mapped_column(
        ForeignKey("retrieval.index_jobs.id", name="job_analyses_job_id_fkey", ondelete="CASCADE"), primary_key=True
    )
    kind: Mapped[str] = mapped_column(Text, primary_key=True)
    sound_track: Mapped[int] = mapped_column(primary_key=True)
    run_id: Mapped[int | None] = mapped_column(BigInteger)
    outcome: Mapped[str | None] = mapped_column(Text)


class SegmentRow(Base):
    """One part of a video, with what was seen, said and written in it."""

    __tablename__ = "segments"
    __table_args__ = (
        UniqueConstraint("video_id", "start_ms", "end_ms", name="segments_video_time_range_key"),
        Index("segments_transcript_tsv_idx", "transcript_tsv", postgresql_using="gin"),
        Index("segments_ocr_tsv_idx", "ocr_tsv", postgresql_using="gin"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(always=True), primary_key=True)
    video_id: Mapped[UUID]
    start_ms: Mapped[int]
    end_ms: Mapped[int]
    visual_embedding: Mapped[Any | None] = mapped_column(Vector)
    transcript: Mapped[str | None] = mapped_column(Text)
    transcript_tsv: Mapped[Any | None] = mapped_column(
        TSVECTOR, Computed("to_tsvector('simple'::regconfig, transcript)", persisted=True)
    )
    transcript_embedding: Mapped[Any | None] = mapped_column(Vector)
    ocr_text: Mapped[str | None] = mapped_column(Text)
    ocr_tsv: Mapped[Any | None] = mapped_column(
        TSVECTOR, Computed("to_tsvector('simple'::regconfig, ocr_text)", persisted=True)
    )
    ocr_embedding: Mapped[Any | None] = mapped_column(Vector)
    ocr_lines: Mapped[Any | None] = mapped_column(JSONB)
    model_version: Mapped[str] = mapped_column(Text)
