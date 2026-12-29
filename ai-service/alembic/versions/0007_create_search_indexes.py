"""Several search indexes of one video, and which one is active (docs/ARCHITECTURE.md, Section 6.5).

Stops without a change if there are segments: no version of the service has ever written one, so nobody
knows where they come from. It also stops if a job refers to an analysis of another video.

Revision ID: 0007
Revises: 0006
"""

from alembic import op

revision = "0007"
down_revision = "0006"
branch_labels = None
depends_on = None


def upgrade() -> None:
    require_no_segments()
    number_the_jobs()
    extend_analysis_runs()
    tie_job_analyses_to_the_video()
    create_search_indexes()
    create_index_analyses()
    create_active_indexes()
    create_job_indexes()
    move_segments_to_indexes()
    for table in ("search_indexes", "index_analyses", "active_indexes", "job_indexes"):
        op.execute(f"REVOKE ALL ON TABLE retrieval.{table} FROM PUBLIC")


def require_no_segments() -> None:
    op.execute("""
        DO $$
        BEGIN
            IF EXISTS (SELECT 1 FROM retrieval.segments) THEN
                RAISE EXCEPTION 'retrieval.segments is not empty, so this migration changes nothing';
            END IF;
        END
        $$
    """)


def number_the_jobs() -> None:
    """The time of a job is no safe order: clocks can go back. The database numbers the jobs instead."""
    op.execute("ALTER TABLE retrieval.index_jobs ADD COLUMN accepted_order bigint")
    op.execute("""
        UPDATE retrieval.index_jobs AS job SET accepted_order = numbered.place
        FROM (SELECT id, row_number() OVER (ORDER BY created_at, id) AS place FROM retrieval.index_jobs) AS numbered
        WHERE numbered.id = job.id
    """)
    op.execute("""
        ALTER TABLE retrieval.index_jobs
            ALTER COLUMN accepted_order SET NOT NULL,
            ALTER COLUMN accepted_order ADD GENERATED ALWAYS AS IDENTITY,
            ADD CONSTRAINT index_jobs_accepted_order_key UNIQUE (accepted_order),
            -- For the foreign keys of the tables that belong to a job and to its video.
            ADD CONSTRAINT index_jobs_id_video_id_key UNIQUE (id, video_id)
    """)
    op.execute("""
        SELECT setval(
            pg_get_serial_sequence('retrieval.index_jobs', 'accepted_order'),
            (SELECT coalesce(max(accepted_order), 0) + 1 FROM retrieval.index_jobs),
            false
        )
    """)


def extend_analysis_runs() -> None:
    op.execute("""
        ALTER TABLE retrieval.analysis_runs
            -- Empty for the runs that exist already. No job continues them, and no index can use them.
            ADD COLUMN video_sha256 text,
            ADD COLUMN is_complete boolean NOT NULL GENERATED ALWAYS AS (batches_done = batch_count) STORED,
            ADD CONSTRAINT analysis_runs_video_sha256_check CHECK (video_sha256 ~ '^[0-9a-f]{64}$'),
            DROP CONSTRAINT analysis_runs_identity_key,
            ADD CONSTRAINT analysis_runs_identity_key UNIQUE NULLS NOT DISTINCT (
                video_id, video_sha256, kind, sound_track, source, model_name, model_version, model_settings,
                is_simulated, method, dimensions
            ),
            -- For the foreign key of job_analyses.
            ADD CONSTRAINT analysis_runs_video_kind_key UNIQUE (id, video_id, kind, sound_track),
            -- For the foreign key of index_analyses.
            ADD CONSTRAINT analysis_runs_usable_key UNIQUE (
                id, video_id, kind, sound_track, video_sha256, is_simulated, is_complete
            )
    """)


def tie_job_analyses_to_the_video() -> None:
    """If a job refers to a run of another video, the last statement fails and nothing is changed."""
    op.execute("ALTER TABLE retrieval.job_analyses ADD COLUMN video_id uuid")
    op.execute("""
        UPDATE retrieval.job_analyses AS analysis SET video_id = job.video_id
        FROM retrieval.index_jobs AS job WHERE job.id = analysis.job_id
    """)
    op.execute("""
        ALTER TABLE retrieval.job_analyses
            ALTER COLUMN video_id SET NOT NULL,
            DROP CONSTRAINT job_analyses_job_id_fkey,
            DROP CONSTRAINT job_analyses_run_id_fkey,
            ADD CONSTRAINT job_analyses_job_id_fkey FOREIGN KEY (job_id, video_id)
                REFERENCES retrieval.index_jobs (id, video_id) ON DELETE CASCADE,
            ADD CONSTRAINT job_analyses_run_id_fkey FOREIGN KEY (run_id, video_id, kind, sound_track)
                REFERENCES retrieval.analysis_runs (id, video_id, kind, sound_track)
    """)
    op.execute("ALTER TABLE retrieval.analysis_runs DROP CONSTRAINT analysis_runs_id_kind_sound_track_key")


def create_search_indexes() -> None:
    op.execute("""
        CREATE TABLE retrieval.search_indexes (
            id                      bigint  GENERATED ALWAYS AS IDENTITY,
            video_id                uuid    NOT NULL,
            -- Which content of the video was analysed.
            video_sha256            text    NOT NULL,
            -- Everything that decides about the segments, as one text.
            identity                text    NOT NULL,
            is_simulated            boolean NOT NULL,
            -- The job that has built it.
            job_id                  uuid    NOT NULL,
            segment_length_ms       integer NOT NULL,
            segment_overlap_ms      integer NOT NULL,
            method_version          integer NOT NULL,
            -- Seconds in which nothing could be seen. That nothing is found there proves nothing.
            missing_picture_seconds integer[] NOT NULL,

            CONSTRAINT search_indexes_pkey PRIMARY KEY (id),
            CONSTRAINT search_indexes_identity_key UNIQUE (video_id, identity),
            -- For the foreign keys of index_analyses, active_indexes and job_indexes.
            CONSTRAINT search_indexes_content_key UNIQUE (id, video_id, video_sha256, is_simulated),
            CONSTRAINT search_indexes_simulated_key UNIQUE (id, video_id, is_simulated),
            CONSTRAINT search_indexes_video_key UNIQUE (id, video_id),
            -- Without ON DELETE: a job whose index exists cannot be deleted.
            CONSTRAINT search_indexes_job_id_fkey FOREIGN KEY (job_id, video_id)
                REFERENCES retrieval.index_jobs (id, video_id),
            CONSTRAINT search_indexes_video_sha256_check CHECK (video_sha256 ~ '^[0-9a-f]{64}$'),
            CONSTRAINT search_indexes_segments_check CHECK (
                segment_length_ms > 0 AND segment_overlap_ms >= 0 AND segment_overlap_ms < segment_length_ms
            )
        )
    """)


def create_index_analyses() -> None:
    op.execute("""
        CREATE TABLE retrieval.index_analyses (
            index_id        bigint  NOT NULL,
            kind            text    NOT NULL,
            sound_track     integer NOT NULL,
            outcome         text    NOT NULL,
            run_id          bigint,

            -- The same values as in the index and in the run. The foreign keys compare them, so an index
            -- can only have complete runs of the same content, and either only simulated ones or none.
            video_id        uuid    NOT NULL,
            video_sha256    text    NOT NULL,
            is_simulated    boolean NOT NULL,
            run_is_complete boolean NOT NULL DEFAULT true,

            CONSTRAINT index_analyses_pkey PRIMARY KEY (index_id, kind, sound_track),
            CONSTRAINT index_analyses_index_id_fkey FOREIGN KEY (index_id, video_id, video_sha256, is_simulated)
                REFERENCES retrieval.search_indexes (id, video_id, video_sha256, is_simulated) ON DELETE CASCADE,
            -- Without ON DELETE: a run that an index uses cannot be deleted.
            CONSTRAINT index_analyses_run_id_fkey FOREIGN KEY (
                run_id, video_id, kind, sound_track, video_sha256, is_simulated, run_is_complete
            ) REFERENCES retrieval.analysis_runs (
                id, video_id, kind, sound_track, video_sha256, is_simulated, is_complete
            ),
            CONSTRAINT index_analyses_kind_check CHECK (kind IN ('speech', 'on-screen text', 'visual vectors')),
            CONSTRAINT index_analyses_complete_check CHECK (run_is_complete),
            CONSTRAINT index_analyses_outcome_check CHECK (
                outcome IN ('COMPLETED', 'NOTHING_TO_ANALYSE', 'NOT_AVAILABLE')
                AND (outcome = 'COMPLETED') = (run_id IS NOT NULL)
            )
        )
    """)
    op.execute("CREATE INDEX index_analyses_run_id_idx ON retrieval.index_analyses (run_id)")


def create_active_indexes() -> None:
    op.execute("""
        CREATE TABLE retrieval.active_indexes (
            -- At most one active index for each video.
            video_id     uuid    NOT NULL,
            index_id     bigint  NOT NULL,
            -- The job that has published it. Not always the one that has built it.
            job_id       uuid    NOT NULL,
            is_simulated boolean NOT NULL DEFAULT false,

            CONSTRAINT active_indexes_pkey PRIMARY KEY (video_id),
            CONSTRAINT active_indexes_index_id_fkey FOREIGN KEY (index_id, video_id, is_simulated)
                REFERENCES retrieval.search_indexes (id, video_id, is_simulated),
            CONSTRAINT active_indexes_job_id_fkey FOREIGN KEY (job_id, video_id)
                REFERENCES retrieval.index_jobs (id, video_id),
            CONSTRAINT active_indexes_real_check CHECK (NOT is_simulated)
        )
    """)


def create_job_indexes() -> None:
    op.execute("""
        CREATE TABLE retrieval.job_indexes (
            job_id   uuid NOT NULL,
            video_id uuid NOT NULL,
            index_id bigint,
            -- Empty from the building of the index until the end of the job.
            outcome  text,

            CONSTRAINT job_indexes_pkey PRIMARY KEY (job_id),
            CONSTRAINT job_indexes_job_id_fkey FOREIGN KEY (job_id, video_id)
                REFERENCES retrieval.index_jobs (id, video_id) ON DELETE CASCADE,
            CONSTRAINT job_indexes_index_id_fkey FOREIGN KEY (index_id, video_id)
                REFERENCES retrieval.search_indexes (id, video_id),
            CONSTRAINT job_indexes_outcome_check CHECK (
                CASE
                    WHEN outcome = 'NOTHING_ANALYSED' THEN index_id IS NULL
                    ELSE index_id IS NOT NULL AND (
                        outcome IS NULL
                        OR outcome IN ('PUBLISHED', 'NEWER_JOB_PUBLISHED', 'WOULD_LOSE_ANALYSIS', 'SIMULATED')
                    )
                END
            )
        )
    """)
    op.execute("CREATE INDEX job_indexes_index_id_idx ON retrieval.job_indexes (index_id)")


def move_segments_to_indexes() -> None:
    op.execute("""
        ALTER TABLE retrieval.segments
            -- Takes segments_video_time_range_key with it.
            DROP COLUMN video_id,
            -- The runs of the index say which models were used.
            DROP COLUMN model_version,
            ADD COLUMN index_id bigint NOT NULL,
            ADD CONSTRAINT segments_index_id_fkey FOREIGN KEY (index_id)
                REFERENCES retrieval.search_indexes (id) ON DELETE CASCADE,
            -- Its index also finds all segments of one search index, because it starts with index_id.
            ADD CONSTRAINT segments_index_time_range_key UNIQUE (index_id, start_ms, end_ms)
    """)


def downgrade() -> None:
    """Only while there is no search index: an index always has segments.

    It also fails, without a change, if two runs differ only in video_sha256, which version 0006 lacks.
    """
    require_no_segments()
    op.execute("""
        ALTER TABLE retrieval.segments
            DROP COLUMN index_id,
            ADD COLUMN video_id uuid NOT NULL,
            ADD COLUMN model_version text NOT NULL,
            ADD CONSTRAINT segments_video_time_range_key UNIQUE (video_id, start_ms, end_ms)
    """)
    op.execute("DROP TABLE retrieval.job_indexes, retrieval.active_indexes, retrieval.index_analyses")
    op.execute("DROP TABLE retrieval.search_indexes")

    op.execute("""
        ALTER TABLE retrieval.job_analyses
            DROP CONSTRAINT job_analyses_job_id_fkey, DROP CONSTRAINT job_analyses_run_id_fkey, DROP COLUMN video_id
    """)
    op.execute("""
        ALTER TABLE retrieval.analysis_runs
            DROP CONSTRAINT analysis_runs_usable_key,
            DROP CONSTRAINT analysis_runs_video_kind_key,
            DROP CONSTRAINT analysis_runs_identity_key,
            DROP COLUMN is_complete,
            DROP COLUMN video_sha256,
            ADD CONSTRAINT analysis_runs_id_kind_sound_track_key UNIQUE (id, kind, sound_track),
            ADD CONSTRAINT analysis_runs_identity_key UNIQUE NULLS NOT DISTINCT (
                video_id, kind, sound_track, source, model_name, model_version, model_settings, is_simulated,
                method, dimensions
            )
    """)
    op.execute("""
        ALTER TABLE retrieval.job_analyses
            ADD CONSTRAINT job_analyses_job_id_fkey FOREIGN KEY (job_id)
                REFERENCES retrieval.index_jobs (id) ON DELETE CASCADE,
            ADD CONSTRAINT job_analyses_run_id_fkey FOREIGN KEY (run_id, kind, sound_track)
                REFERENCES retrieval.analysis_runs (id, kind, sound_track)
    """)
    op.execute("""
        ALTER TABLE retrieval.index_jobs
            DROP CONSTRAINT index_jobs_id_video_id_key,
            DROP CONSTRAINT index_jobs_accepted_order_key,
            DROP COLUMN accepted_order
    """)
