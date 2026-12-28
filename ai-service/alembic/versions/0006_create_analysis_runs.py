"""What the models found out, and how far each analysis has come (docs/ARCHITECTURE.md, Section 6.4).

Revision ID: 0006
Revises: 0005
"""

from alembic import op

revision = "0006"
down_revision = "0005"
branch_labels = None
depends_on = None


def upgrade() -> None:
    create_analysis_runs()
    create_results()
    create_job_analyses()
    for table in ("analysis_runs", "spoken_parts", "picture_texts", "picture_vectors", "job_analyses"):
        op.execute(f"REVOKE ALL ON TABLE retrieval.{table} FROM PUBLIC")
    extend_existing_tables()


def create_analysis_runs() -> None:
    op.execute("""
        CREATE TABLE retrieval.analysis_runs (
            id              bigint  GENERATED ALWAYS AS IDENTITY,
            -- The video belongs to the backend, in the core schema: no foreign key.
            video_id        uuid    NOT NULL,

            -- The identity. If one of these differs, it is another run, and no result is used for both.
            kind            text    NOT NULL,
            sound_track     integer NOT NULL,
            source          text    NOT NULL,
            model_name      text    NOT NULL,
            model_version   text    NOT NULL,
            model_settings  text    NOT NULL,
            is_simulated    boolean NOT NULL,
            method          text    NOT NULL,
            dimensions      integer,

            batch_count     integer NOT NULL,
            batches_done    integer NOT NULL DEFAULT 0,
            missing_seconds integer[] NOT NULL DEFAULT '{}',

            CONSTRAINT analysis_runs_pkey PRIMARY KEY (id),
            CONSTRAINT analysis_runs_identity_key UNIQUE NULLS NOT DISTINCT (
                video_id, kind, sound_track, source, model_name, model_version, model_settings, is_simulated,
                method, dimensions
            ),
            -- For the foreign key of picture_vectors.
            CONSTRAINT analysis_runs_id_dimensions_key UNIQUE (id, dimensions),
            -- For the foreign key of job_analyses.
            CONSTRAINT analysis_runs_id_kind_sound_track_key UNIQUE (id, kind, sound_track),
            CONSTRAINT analysis_runs_kind_check CHECK (kind IN ('speech', 'on-screen text', 'visual vectors')),
            CONSTRAINT analysis_runs_sound_track_check CHECK (sound_track >= 0),
            -- An index entry can have at most 2704 bytes. These together stay below it.
            CONSTRAINT analysis_runs_length_check CHECK (
                octet_length(source) <= 300 AND octet_length(model_name) <= 100
                AND octet_length(model_version) <= 100 AND octet_length(model_settings) <= 1000
                AND octet_length(method) <= 200
            ),
            CONSTRAINT analysis_runs_model_check CHECK (btrim(model_name) <> '' AND btrim(model_version) <> ''),
            -- Only vectors have a size, and they always have one.
            CONSTRAINT analysis_runs_dimensions_check CHECK (
                (kind = 'visual vectors') = (dimensions IS NOT NULL) AND dimensions > 0
            ),
            CONSTRAINT analysis_runs_batches_check CHECK (batch_count > 0 AND batches_done BETWEEN 0 AND batch_count)
        )
    """)


def create_results() -> None:
    op.execute("""
        CREATE TABLE retrieval.spoken_parts (
            run_id       bigint  NOT NULL,
            batch_number integer NOT NULL,
            position     integer NOT NULL,
            start_ms     integer NOT NULL,
            end_ms       integer NOT NULL,
            text         text    NOT NULL,

            CONSTRAINT spoken_parts_pkey PRIMARY KEY (run_id, batch_number, position),
            CONSTRAINT spoken_parts_run_id_fkey FOREIGN KEY (run_id)
                REFERENCES retrieval.analysis_runs (id) ON DELETE CASCADE,
            CONSTRAINT spoken_parts_order_check CHECK (batch_number >= 0 AND position >= 0),
            CONSTRAINT spoken_parts_time_check CHECK (start_ms >= 0 AND end_ms > start_ms),
            CONSTRAINT spoken_parts_text_check CHECK (btrim(text) <> '')
        )
    """)
    op.execute("CREATE INDEX spoken_parts_run_id_start_ms_idx ON retrieval.spoken_parts (run_id, start_ms)")
    op.execute("""
        CREATE TABLE retrieval.picture_texts (
            run_id  bigint  NOT NULL,
            time_ms integer NOT NULL,
            -- Text and confidence of each line. An empty list: the picture was read and has no text.
            lines   jsonb   NOT NULL,

            CONSTRAINT picture_texts_pkey PRIMARY KEY (run_id, time_ms),
            CONSTRAINT picture_texts_run_id_fkey FOREIGN KEY (run_id)
                REFERENCES retrieval.analysis_runs (id) ON DELETE CASCADE,
            CONSTRAINT picture_texts_time_check CHECK (time_ms >= 0),
            CONSTRAINT picture_texts_lines_check CHECK (jsonb_typeof(lines) = 'array')
        )
    """)
    op.execute("""
        CREATE TABLE retrieval.picture_vectors (
            run_id     bigint  NOT NULL,
            time_ms    integer NOT NULL,
            dimensions integer NOT NULL,
            embedding  vector  NOT NULL,

            CONSTRAINT picture_vectors_pkey PRIMARY KEY (run_id, time_ms),
            -- With the size in the key, a run cannot contain vectors of two sizes, and a run of another
            -- kind, which has no size, none at all.
            CONSTRAINT picture_vectors_run_id_dimensions_fkey FOREIGN KEY (run_id, dimensions)
                REFERENCES retrieval.analysis_runs (id, dimensions) ON DELETE CASCADE,
            CONSTRAINT picture_vectors_time_check CHECK (time_ms >= 0),
            CONSTRAINT picture_vectors_dimensions_check CHECK (vector_dims(embedding) = dimensions)
        )
    """)


def create_job_analyses() -> None:
    op.execute("""
        CREATE TABLE retrieval.job_analyses (
            job_id      uuid    NOT NULL,
            kind        text    NOT NULL,
            sound_track integer NOT NULL,
            run_id      bigint,
            -- Empty while the analysis is not finished.
            outcome     text,

            CONSTRAINT job_analyses_pkey PRIMARY KEY (job_id, kind, sound_track),
            CONSTRAINT job_analyses_job_id_fkey FOREIGN KEY (job_id)
                REFERENCES retrieval.index_jobs (id) ON DELETE CASCADE,
            -- With kind and track in the key, the run is really one of this kind. Without ON DELETE: a run
            -- that a job refers to cannot be deleted.
            CONSTRAINT job_analyses_run_id_fkey FOREIGN KEY (run_id, kind, sound_track)
                REFERENCES retrieval.analysis_runs (id, kind, sound_track),
            CONSTRAINT job_analyses_kind_check CHECK (kind IN ('speech', 'on-screen text', 'visual vectors')),
            CONSTRAINT job_analyses_outcome_check CHECK (
                CASE
                    WHEN outcome IS NULL OR outcome = 'COMPLETED' THEN run_id IS NOT NULL
                    ELSE outcome IN ('NOTHING_TO_ANALYSE', 'NOT_AVAILABLE') AND run_id IS NULL
                END
            )
        )
    """)
    op.execute("CREATE INDEX job_analyses_run_id_idx ON retrieval.job_analyses (run_id)")


def extend_existing_tables() -> None:
    op.execute("""
        ALTER TABLE retrieval.index_jobs
            ADD COLUMN attempts_without_progress integer NOT NULL DEFAULT 0,
            -- Empty until the whole file was read once, and for the jobs that exist already.
            ADD COLUMN video_sha256 text
    """)
    # Nobody knows whether earlier attempts got anywhere, so none of them is forgiven.
    op.execute("UPDATE retrieval.index_jobs SET attempts_without_progress = attempts")
    op.execute("""
        ALTER TABLE retrieval.index_jobs
            ADD CONSTRAINT index_jobs_progress_check CHECK (attempts_without_progress BETWEEN 0 AND attempts),
            ADD CONSTRAINT index_jobs_video_sha256_check CHECK (video_sha256 ~ '^[0-9a-f]{64}$')
    """)
    # Empty for the pictures that exist already. An unfinished job with such pictures collects them anew.
    op.execute("""
        ALTER TABLE retrieval.visual_evidence
            ADD COLUMN sha256 text,
            ADD CONSTRAINT visual_evidence_sha256_check CHECK (sha256 ~ '^[0-9a-f]{64}$')
    """)


def downgrade() -> None:
    op.execute("ALTER TABLE retrieval.visual_evidence DROP COLUMN sha256")
    op.execute("ALTER TABLE retrieval.index_jobs DROP COLUMN attempts_without_progress, DROP COLUMN video_sha256")
    op.execute("DROP TABLE retrieval.job_analyses")
    op.execute("DROP TABLE retrieval.spoken_parts, retrieval.picture_texts, retrieval.picture_vectors")
    op.execute("DROP TABLE retrieval.analysis_runs")
