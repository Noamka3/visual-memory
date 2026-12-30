-- The picture that stands for a video (schema core, owned by backend_app; see docs/ARCHITECTURE.md §11.9).
-- At most one for each video, taken over from the ai-service. In a table of its own, so that reading
-- videos never reads pictures.

-- For the foreign key below: a job together with its video.
ALTER TABLE ingestion_jobs ADD CONSTRAINT ingestion_jobs_id_video_id_key UNIQUE (id, video_id);

CREATE TABLE video_thumbnails (
    video_id uuid  NOT NULL,
    job_id   uuid  NOT NULL,
    jpeg     bytea NOT NULL,

    CONSTRAINT video_thumbnails_pkey PRIMARY KEY (video_id),
    -- The picture comes from a job of this very video. No ON DELETE action: removing old jobs must not
    -- remove the picture of a video that still exists, so the job it came from has to stay.
    CONSTRAINT video_thumbnails_job_fkey FOREIGN KEY (job_id, video_id) REFERENCES ingestion_jobs (id, video_id),
    -- It begins and ends like a JPEG. This does not prove that the picture between is valid.
    CONSTRAINT video_thumbnails_jpeg_check CHECK (
        octet_length(jpeg) BETWEEN 5 AND 1000000
        AND substring(jpeg FROM 1 FOR 3) = '\xffd8ff'::bytea
        AND substring(jpeg FROM octet_length(jpeg) - 1) = '\xffd9'::bytea
    )
);

-- Only the owner (backend_app) may access the table; stated explicitly, not left to defaults.
REVOKE ALL ON TABLE video_thumbnails FROM PUBLIC;
