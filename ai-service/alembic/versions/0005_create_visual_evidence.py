"""Kept pictures of a video, and how far their extraction has come (docs/ARCHITECTURE.md, Section 6.3).

The pictures themselves are files. The new columns are empty for the jobs that exist already.

Revision ID: 0005
Revises: 0004
"""

from alembic import op

revision = "0005"
down_revision = "0004"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE retrieval.visual_evidence (
            job_id            uuid    NOT NULL,
            time_ms           integer NOT NULL,
            observed_until_ms integer NOT NULL,
            width             integer NOT NULL,
            height            integer NOT NULL,
            size_bytes        integer NOT NULL,

            -- Also the name of the file: <job_id>/<time_ms>.jpg
            CONSTRAINT visual_evidence_pkey PRIMARY KEY (job_id, time_ms),
            CONSTRAINT visual_evidence_job_id_fkey FOREIGN KEY (job_id)
                REFERENCES retrieval.index_jobs (id) ON DELETE CASCADE,
            CONSTRAINT visual_evidence_time_check CHECK (time_ms >= 0 AND observed_until_ms > time_ms),
            CONSTRAINT visual_evidence_size_check CHECK (width > 0 AND height > 0 AND size_bytes > 0)
        )
    """)
    op.execute("REVOKE ALL ON TABLE retrieval.visual_evidence FROM PUBLIC")
    op.execute("""
        ALTER TABLE retrieval.index_jobs
            -- With which settings the evidence was made, and up to which time of the video it is complete.
            ADD COLUMN evidence_settings text,
            ADD COLUMN evidence_until_ms integer,
            -- Seconds in which the file has pictures but none could be decoded. Pictures that were seen and
            -- not kept, because they showed nothing new, are not counted here.
            ADD COLUMN evidence_missing_seconds integer[] NOT NULL DEFAULT '{}',
            ADD CONSTRAINT index_jobs_evidence_check CHECK (
                (evidence_settings IS NULL) = (evidence_until_ms IS NULL) AND evidence_until_ms >= 0
            )
    """)


def downgrade() -> None:
    op.execute("""
        ALTER TABLE retrieval.index_jobs
            DROP COLUMN evidence_settings, DROP COLUMN evidence_until_ms, DROP COLUMN evidence_missing_seconds
    """)
    op.execute("DROP TABLE retrieval.visual_evidence")
