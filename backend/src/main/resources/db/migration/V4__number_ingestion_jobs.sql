-- Which job of a video is the latest (schema core, owned by backend_app; see docs/ARCHITECTURE.md §10.1).
-- The time of a job is no safe order: a clock can go back, and two jobs can have the same time. So the
-- database numbers the jobs as they are added, like retrieval.index_jobs in the ai-service.

ALTER TABLE ingestion_jobs ADD COLUMN accepted_order bigint;

-- Existing jobs keep the order that they had until now: by time, and of two with the same time the
-- smaller id counted as the later one.
UPDATE ingestion_jobs AS job
SET accepted_order = numbered.place
FROM (SELECT id, row_number() OVER (ORDER BY created_at, id DESC) AS place FROM ingestion_jobs) AS numbered
WHERE numbered.id = job.id;

ALTER TABLE ingestion_jobs
    ALTER COLUMN accepted_order SET NOT NULL,
    ALTER COLUMN accepted_order ADD GENERATED ALWAYS AS IDENTITY,
    -- An identity column alone does not promise different numbers.
    ADD CONSTRAINT ingestion_jobs_accepted_order_key UNIQUE (accepted_order);

-- The next job gets the number after the largest one, or 1 if there is none.
SELECT setval(
    pg_get_serial_sequence('ingestion_jobs', 'accepted_order'),
    (SELECT coalesce(max(accepted_order), 0) + 1 FROM ingestion_jobs),
    false
);

-- A video's latest job, and FK checks: the same use as before, in the new order.
DROP INDEX ingestion_jobs_video_id_created_at_idx;
CREATE INDEX ingestion_jobs_video_id_accepted_order_idx ON ingestion_jobs (video_id, accepted_order DESC);
