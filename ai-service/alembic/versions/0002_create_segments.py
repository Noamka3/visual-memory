"""Video segments: what was seen, said and written in each part of a video (docs/ARCHITECTURE.md, Section 10.1).

Revision ID: 0002
Revises: 0001
"""

from alembic import op

revision = "0002"
down_revision = "0001"
branch_labels = None
depends_on = None


def upgrade() -> None:
    # The vector columns have no fixed size: it depends on the models, which are chosen in Phase 3.
    # The tsvector columns are filled by PostgreSQL. 'simple' assumes no language.
    op.execute("""
        CREATE TABLE retrieval.segments (
            id                   bigint  GENERATED ALWAYS AS IDENTITY,
            -- The video belongs to the backend, in the core schema: no foreign key.
            video_id             uuid    NOT NULL,
            start_ms             integer NOT NULL,
            end_ms               integer NOT NULL,
            visual_embedding     vector,
            transcript           text,
            transcript_tsv       tsvector GENERATED ALWAYS AS (to_tsvector('simple'::regconfig, transcript)) STORED,
            transcript_embedding vector,
            ocr_text             text,
            ocr_tsv              tsvector GENERATED ALWAYS AS (to_tsvector('simple'::regconfig, ocr_text)) STORED,
            ocr_embedding        vector,
            ocr_lines            jsonb,
            model_version        text    NOT NULL,

            CONSTRAINT segments_pkey PRIMARY KEY (id),
            CONSTRAINT segments_time_range_check CHECK (start_ms >= 0 AND end_ms > start_ms),
            -- Its index also finds all segments of one video, because it starts with video_id.
            CONSTRAINT segments_video_time_range_key UNIQUE (video_id, start_ms, end_ms)
        )
    """)
    op.execute("CREATE INDEX segments_transcript_tsv_idx ON retrieval.segments USING gin (transcript_tsv)")
    op.execute("CREATE INDEX segments_ocr_tsv_idx ON retrieval.segments USING gin (ocr_tsv)")
    op.execute("REVOKE ALL ON TABLE retrieval.segments FROM PUBLIC")


def downgrade() -> None:
    op.execute("DROP TABLE retrieval.segments")
