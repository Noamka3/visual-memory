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
    Boolean,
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

from app.db.base import DB_SCHEMA, Base


def columns_of(table: str, *columns: str) -> list[str]:
    """What a foreign key of several columns refers to."""
    return [f"{DB_SCHEMA}.{table}.{column}" for column in columns]


# A row that belongs to a job and names its video can only name the right one.
JOB_OF_THE_VIDEO = columns_of("index_jobs", "id", "video_id")


class IndexJobRow(Base):
    """One request from the backend to process a video."""

    __tablename__ = "index_jobs"
    __table_args__ = (
        Index("index_jobs_status_created_at_idx", "status", "created_at"),
        UniqueConstraint("accepted_order", name="index_jobs_accepted_order_key"),
        UniqueConstraint("id", "video_id", name="index_jobs_id_video_id_key"),
    )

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
    # Given by the database when the job is stored, and not part of IndexJob.
    accepted_order: Mapped[int] = mapped_column(BigInteger, Identity(always=True))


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
            *("video_id", "video_sha256", "kind", "sound_track", "source"),
            *("model_name", "model_version", "model_settings", "is_simulated", "method", "dimensions"),
            name="analysis_runs_identity_key",
            postgresql_nulls_not_distinct=True,
        ),
        UniqueConstraint("id", "dimensions", name="analysis_runs_id_dimensions_key"),
        UniqueConstraint("id", "video_id", "kind", "sound_track", name="analysis_runs_video_kind_key"),
        UniqueConstraint(
            *("id", "video_id", "kind", "sound_track", "video_sha256", "is_simulated", "is_complete"),
            name="analysis_runs_usable_key",
        ),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(always=True), primary_key=True)
    video_id: Mapped[UUID]
    # Empty for the runs from before it was saved. They are not used any more.
    video_sha256: Mapped[str | None] = mapped_column(Text)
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
    is_complete: Mapped[bool] = mapped_column(Boolean, Computed("batches_done = batch_count", persisted=True))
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


class TextVectorRow(Base):
    """The vector of one text, whichever segments contain it."""

    __tablename__ = "text_vectors"
    __table_args__ = (
        ForeignKeyConstraint(
            ["run_id", "dimensions"],
            columns_of("analysis_runs", "id", "dimensions"),
            name="text_vectors_run_id_dimensions_fkey",
            ondelete="CASCADE",
        ),
    )

    run_id: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    text_sha256: Mapped[str] = mapped_column(Text, primary_key=True)
    piece_count: Mapped[int | None]
    dimensions: Mapped[int]
    embedding: Mapped[Any | None] = mapped_column(Vector)
    problem: Mapped[str | None] = mapped_column(Text)


class JobAnalysisRow(Base):
    """What became of one kind of analysis in one job, and which run it used."""

    __tablename__ = "job_analyses"
    __table_args__ = (
        ForeignKeyConstraint(
            ["job_id", "video_id"], JOB_OF_THE_VIDEO, name="job_analyses_job_id_fkey", ondelete="CASCADE"
        ),
        ForeignKeyConstraint(
            ["run_id", "video_id", "kind", "sound_track"],
            columns_of("analysis_runs", "id", "video_id", "kind", "sound_track"),
            name="job_analyses_run_id_fkey",
        ),
        Index("job_analyses_run_id_idx", "run_id"),
    )

    job_id: Mapped[UUID] = mapped_column(primary_key=True)
    video_id: Mapped[UUID]
    kind: Mapped[str] = mapped_column(Text, primary_key=True)
    sound_track: Mapped[int] = mapped_column(primary_key=True)
    run_id: Mapped[int | None] = mapped_column(BigInteger)
    outcome: Mapped[str | None] = mapped_column(Text)


class SearchIndexRow(Base):
    """One set of segments of a video. It never changes."""

    __tablename__ = "search_indexes"
    __table_args__ = (
        UniqueConstraint("video_id", "identity", name="search_indexes_identity_key"),
        UniqueConstraint("id", "video_id", "video_sha256", "is_simulated", name="search_indexes_content_key"),
        UniqueConstraint("id", "video_id", "is_simulated", name="search_indexes_simulated_key"),
        UniqueConstraint("id", "video_id", name="search_indexes_video_key"),
        ForeignKeyConstraint(["job_id", "video_id"], JOB_OF_THE_VIDEO, name="search_indexes_job_id_fkey"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(always=True), primary_key=True)
    video_id: Mapped[UUID]
    video_sha256: Mapped[str] = mapped_column(Text)
    identity: Mapped[str] = mapped_column(Text)
    is_simulated: Mapped[bool]
    job_id: Mapped[UUID]
    segment_length_ms: Mapped[int]
    segment_overlap_ms: Mapped[int]
    method_version: Mapped[int]
    missing_picture_seconds: Mapped[list[int]] = mapped_column(ARRAY(Integer))


class IndexAnalysisRow(Base):
    """One kind of analysis in an index, and the run that has its results."""

    __tablename__ = "index_analyses"
    __table_args__ = (
        ForeignKeyConstraint(
            ["index_id", "video_id", "video_sha256", "is_simulated"],
            columns_of("search_indexes", "id", "video_id", "video_sha256", "is_simulated"),
            name="index_analyses_index_id_fkey",
            ondelete="CASCADE",
        ),
        ForeignKeyConstraint(
            ["run_id", "video_id", "kind", "sound_track", "video_sha256", "is_simulated", "run_is_complete"],
            columns_of(
                *("analysis_runs", "id", "video_id", "kind", "sound_track"),
                *("video_sha256", "is_simulated", "is_complete"),
            ),
            name="index_analyses_run_id_fkey",
        ),
        Index("index_analyses_run_id_idx", "run_id"),
    )

    index_id: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    kind: Mapped[str] = mapped_column(Text, primary_key=True)
    sound_track: Mapped[int] = mapped_column(primary_key=True)
    outcome: Mapped[str] = mapped_column(Text)
    run_id: Mapped[int | None] = mapped_column(BigInteger)
    video_id: Mapped[UUID]
    video_sha256: Mapped[str] = mapped_column(Text)
    is_simulated: Mapped[bool]
    run_is_complete: Mapped[bool] = mapped_column(server_default="true")


class ActiveIndexRow(Base):
    """The index of a video that a search uses, and the job that has published it."""

    __tablename__ = "active_indexes"
    __table_args__ = (
        ForeignKeyConstraint(
            ["index_id", "video_id", "is_simulated"],
            columns_of("search_indexes", "id", "video_id", "is_simulated"),
            name="active_indexes_index_id_fkey",
        ),
        ForeignKeyConstraint(["job_id", "video_id"], JOB_OF_THE_VIDEO, name="active_indexes_job_id_fkey"),
    )

    video_id: Mapped[UUID] = mapped_column(primary_key=True)
    index_id: Mapped[int] = mapped_column(BigInteger)
    job_id: Mapped[UUID]
    is_simulated: Mapped[bool] = mapped_column(server_default="false")


class JobIndexRow(Base):
    """The index of a job, and whether it became the active one."""

    __tablename__ = "job_indexes"
    __table_args__ = (
        ForeignKeyConstraint(
            ["job_id", "video_id"], JOB_OF_THE_VIDEO, name="job_indexes_job_id_fkey", ondelete="CASCADE"
        ),
        ForeignKeyConstraint(
            ["index_id", "video_id"],
            columns_of("search_indexes", "id", "video_id"),
            name="job_indexes_index_id_fkey",
        ),
        Index("job_indexes_index_id_idx", "index_id"),
    )

    job_id: Mapped[UUID] = mapped_column(primary_key=True)
    video_id: Mapped[UUID]
    index_id: Mapped[int | None] = mapped_column(BigInteger)
    outcome: Mapped[str | None] = mapped_column(Text)


class SegmentRow(Base):
    """One part of a video in one index, with what was seen, said and written in it."""

    __tablename__ = "segments"
    __table_args__ = (
        UniqueConstraint("index_id", "start_ms", "end_ms", name="segments_index_time_range_key"),
        Index("segments_transcript_tsv_idx", "transcript_tsv", postgresql_using="gin"),
        Index("segments_ocr_tsv_idx", "ocr_tsv", postgresql_using="gin"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(always=True), primary_key=True)
    index_id: Mapped[int] = mapped_column(
        ForeignKey("retrieval.search_indexes.id", name="segments_index_id_fkey", ondelete="CASCADE")
    )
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
    # Without the option, None would be stored as the JSON value "null", which is not an empty column.
    ocr_lines: Mapped[Any | None] = mapped_column(JSONB(none_as_null=True))
