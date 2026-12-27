"""The tables of the retrieval schema, as Python classes.

The migrations in alembic/versions create the tables and are the only place for the CHECK rules.
`alembic check` compares columns, indexes and unique constraints here with the database.
"""

from datetime import datetime
from typing import Any
from uuid import UUID

from pgvector.sqlalchemy import Vector
from sqlalchemy import BigInteger, Computed, DateTime, ForeignKey, Identity, Index, Integer, Text, UniqueConstraint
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
