-- Courses and folders for videos (schema core, owned by backend_app; see docs/ARCHITECTURE.md §11.8).
-- A folder without a parent is a course. That a parent must itself be a course (two levels at most)
-- is checked by the application: a CHECK constraint cannot look at another row.

CREATE TABLE folders (
    id         uuid        NOT NULL,
    name       text        NOT NULL,
    parent_id  uuid,
    created_at timestamptz NOT NULL,

    CONSTRAINT folders_pkey PRIMARY KEY (id),
    -- Deleting a course deletes its folders.
    CONSTRAINT folders_parent_id_fkey FOREIGN KEY (parent_id) REFERENCES folders (id) ON DELETE CASCADE,
    -- 1..100 characters, stored trimmed, no control characters.
    CONSTRAINT folders_name_check CHECK (
        char_length(name) BETWEEN 1 AND 100
        AND name = btrim(name)
        AND name !~ '[[:cntrl:]]'
    )
);

-- One name per place, whatever its case. NULLS NOT DISTINCT makes this hold for courses too: their
-- parent_id is NULL, and two NULLs would otherwise count as different places.
CREATE UNIQUE INDEX folders_parent_id_name_key ON folders (parent_id, lower(name)) NULLS NOT DISTINCT;

-- NULL means that the video is in no folder. Deleting a folder never deletes a video.
ALTER TABLE videos
    ADD COLUMN folder_id uuid,
    ADD CONSTRAINT videos_folder_id_fkey FOREIGN KEY (folder_id) REFERENCES folders (id) ON DELETE SET NULL;

-- Serves the listing of one folder, and the foreign key when a folder is deleted.
CREATE INDEX videos_folder_id_idx ON videos (folder_id);

-- Only the owner (backend_app) may access the table; stated explicitly, not left to defaults.
REVOKE ALL ON TABLE folders FROM PUBLIC;
