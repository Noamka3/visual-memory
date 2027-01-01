-- Files and rows share no transaction. So the database keeps a note of every file that may exist although
-- no video refers to it (schema core, owned by backend_app; see docs/ARCHITECTURE.md §10.5).

-- The storage directory that belongs to this database. It has the same identifier in the file .storage-id.
CREATE TABLE video_storage (
    id          uuid    NOT NULL,
    is_only_row boolean NOT NULL DEFAULT true,

    CONSTRAINT video_storage_pkey PRIMARY KEY (id),
    CONSTRAINT video_storage_is_only_row_key UNIQUE (is_only_row),
    CONSTRAINT video_storage_is_only_row_check CHECK (is_only_row)
);

CREATE TABLE unattached_files (
    storage_key text        NOT NULL,
    storage_id  uuid        NOT NULL,
    state       text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT unattached_files_pkey PRIMARY KEY (storage_key),
    -- A backend that still works with another directory cannot add a note, and the database cannot be
    -- given to another directory while there are notes about this one.
    CONSTRAINT unattached_files_storage_id_fkey FOREIGN KEY (storage_id) REFERENCES video_storage (id),
    -- UPLOADING: an upload works on it, nobody may delete the file.
    -- TO_DELETE: decided for good, anybody may delete the file, at any time and also twice.
    CONSTRAINT unattached_files_state_check CHECK (state IN ('UPLOADING', 'TO_DELETE')),
    -- The same form as videos_storage_key_check.
    CONSTRAINT unattached_files_storage_key_check CHECK (
        storage_key ~ '^videos/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.(mp4|webm)$'
    )
);

-- Only the owner (backend_app) may access the tables; stated explicitly, not left to defaults.
REVOKE ALL ON TABLE video_storage, unattached_files FROM PUBLIC;
