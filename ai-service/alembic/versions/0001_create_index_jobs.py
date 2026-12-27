"""Processing jobs (docs/ARCHITECTURE.md, Sections 5.4, 5.5 and 10.1).

A job arrives from the backend and keeps the backend's id, so the same job is never stored twice.

Revision ID: 0001
Revises:
"""

from alembic import op

revision = "0001"
down_revision = None
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.execute(r"""
        CREATE TABLE retrieval.index_jobs (
            id            uuid        NOT NULL,
            -- The video belongs to the backend, in the core schema: no foreign key.
            video_id      uuid        NOT NULL,
            storage_key   text        NOT NULL,
            status        text        NOT NULL,
            current_step  text,
            attempts      integer     NOT NULL DEFAULT 0,
            started_at    timestamptz,
            error_message text,
            created_at    timestamptz NOT NULL,

            CONSTRAINT index_jobs_pkey PRIMARY KEY (id),
            -- The same rule as core.videos: only keys the backend generates, never a free path.
            CONSTRAINT index_jobs_storage_key_check CHECK (
                storage_key ~ '^videos/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.(mp4|webm)$'
            ),
            CONSTRAINT index_jobs_status_check CHECK (
                status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')
            ),
            CONSTRAINT index_jobs_attempts_check CHECK (attempts >= 0),
            CONSTRAINT index_jobs_running_started_check CHECK (status <> 'RUNNING' OR started_at IS NOT NULL),
            CONSTRAINT index_jobs_error_message_check CHECK (char_length(error_message) <= 2000)
        )
    """)
    # The worker looks for the oldest waiting job.
    op.execute("CREATE INDEX index_jobs_status_created_at_idx ON retrieval.index_jobs (status, created_at)")
    op.execute("REVOKE ALL ON TABLE retrieval.index_jobs FROM PUBLIC")


def downgrade() -> None:
    op.execute("DROP TABLE retrieval.index_jobs")
