-- Ingestion jobs (schema core, owned by backend_app; see docs/ARCHITECTURE.md §5 and §10.1).
-- A job is committed as PENDING in the same transaction as its video. In Phase 2 the
-- dispatcher claims due PENDING jobs; the job id is the idempotency key towards the ai-service.

CREATE TABLE ingestion_jobs (
    id              uuid        NOT NULL,
    video_id        uuid        NOT NULL,
    status          text        NOT NULL,
    submit_attempts integer     NOT NULL DEFAULT 0,
    next_attempt_at timestamptz,
    last_error      text,
    submitted_at    timestamptz,
    created_at      timestamptz NOT NULL,
    updated_at      timestamptz NOT NULL,

    CONSTRAINT ingestion_jobs_pkey PRIMARY KEY (id),
    -- No ON DELETE action: deleting videos is not part of Phase 1, so a referenced video
    -- cannot be deleted until that behaviour is designed.
    CONSTRAINT ingestion_jobs_video_id_fkey FOREIGN KEY (video_id) REFERENCES videos (id),

    CONSTRAINT ingestion_jobs_status_check CHECK (
        status IN ('PENDING', 'SUBMITTED', 'PROCESSING', 'SUCCEEDED', 'FAILED')
    ),
    CONSTRAINT ingestion_jobs_submit_attempts_check CHECK (submit_attempts >= 0),
    -- A PENDING job must say when it is due; the dispatcher scans on (status, next_attempt_at).
    CONSTRAINT ingestion_jobs_pending_due_check CHECK (status <> 'PENDING' OR next_attempt_at IS NOT NULL),
    -- Bounded so a remote error message can never grow a row without limit.
    CONSTRAINT ingestion_jobs_last_error_check CHECK (last_error IS NULL OR char_length(last_error) <= 2000),
    CONSTRAINT ingestion_jobs_updated_at_check CHECK (updated_at >= created_at)
);

-- Dispatcher scan for due jobs (ARCHITECTURE §10.1).
CREATE INDEX ingestion_jobs_status_next_attempt_idx ON ingestion_jobs (status, next_attempt_at);

-- A job's video, newest first: latest job in the video details, and FK checks
-- (PostgreSQL does not index referencing columns automatically).
CREATE INDEX ingestion_jobs_video_id_created_at_idx ON ingestion_jobs (video_id, created_at DESC);

REVOKE ALL ON TABLE ingestion_jobs FROM PUBLIC;
