-- Uploaded videos (schema core, owned by backend_app; see docs/ARCHITECTURE.md §10.1).
-- Objects are created unqualified: Flyway runs with default-schema=core.
-- Constraints mirror the application's validation as a last line of defence.

CREATE TABLE videos (
    id           uuid        NOT NULL,
    title        text        NOT NULL,
    storage_key  text        NOT NULL,
    content_type text        NOT NULL,
    size_bytes   bigint      NOT NULL,
    duration_ms  bigint,
    status       text        NOT NULL,
    created_at   timestamptz NOT NULL,

    CONSTRAINT videos_pkey PRIMARY KEY (id),
    CONSTRAINT videos_storage_key_key UNIQUE (storage_key),

    -- 1..200 characters after trimming, no control characters (same rule as the upload API).
    CONSTRAINT videos_title_check CHECK (
        char_length(btrim(title)) BETWEEN 1 AND 200
        AND title !~ '[[:cntrl:]]'
    ),
    -- Server-generated key only: "videos/<uuid>.<mp4|webm>". No user path can reach the disk.
    CONSTRAINT videos_storage_key_check CHECK (
        storage_key ~ '^videos/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.(mp4|webm)$'
    ),
    -- The type detected by the server, not the type declared by the client.
    CONSTRAINT videos_content_type_check CHECK (content_type IN ('video/mp4', 'video/webm')),
    CONSTRAINT videos_size_bytes_check CHECK (size_bytes > 0),
    -- Unknown until media processing exists (deferred; NULL in Phase 1).
    CONSTRAINT videos_duration_ms_check CHECK (duration_ms IS NULL OR duration_ms > 0),
    CONSTRAINT videos_status_check CHECK (status IN ('UPLOADED', 'PROCESSING', 'INDEXED', 'FAILED'))
);

-- Only the owner (backend_app) may access the table; stated explicitly, not left to defaults.
REVOKE ALL ON TABLE videos FROM PUBLIC;
