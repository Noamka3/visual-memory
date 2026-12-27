"""The chosen picture of a video, until the backend has fetched it (docs/ARCHITECTURE.md, Section 11.9).

Revision ID: 0004
Revises: 0003
"""

from alembic import op

revision = "0004"
down_revision = "0003"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE retrieval.thumbnails (
            -- One picture for each job, so a repeated attempt replaces it.
            job_id uuid  NOT NULL,
            jpeg   bytea NOT NULL,

            CONSTRAINT thumbnails_pkey PRIMARY KEY (job_id),
            CONSTRAINT thumbnails_job_id_fkey FOREIGN KEY (job_id)
                REFERENCES retrieval.index_jobs (id) ON DELETE CASCADE,
            CONSTRAINT thumbnails_jpeg_size_check CHECK (octet_length(jpeg) BETWEEN 1 AND 1000000)
        )
    """)
    op.execute("REVOKE ALL ON TABLE retrieval.thumbnails FROM PUBLIC")


def downgrade() -> None:
    op.execute("DROP TABLE retrieval.thumbnails")
