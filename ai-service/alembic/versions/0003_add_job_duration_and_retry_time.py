"""The length of the video, and when a job may be tried again (docs/ARCHITECTURE.md, Section 6.2).

Both are empty for the jobs that exist already.

Revision ID: 0003
Revises: 0002
"""

from alembic import op

revision = "0003"
down_revision = "0002"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.execute("""
        ALTER TABLE retrieval.index_jobs
            ADD COLUMN duration_ms integer,
            -- Set only while a job waits after a temporary problem.
            ADD COLUMN retry_at timestamptz,
            ADD CONSTRAINT index_jobs_duration_ms_check CHECK (duration_ms > 0),
            ADD CONSTRAINT index_jobs_retry_at_check CHECK (retry_at IS NULL OR status = 'QUEUED')
    """)


def downgrade() -> None:
    op.execute("ALTER TABLE retrieval.index_jobs DROP COLUMN duration_ms, DROP COLUMN retry_at")
