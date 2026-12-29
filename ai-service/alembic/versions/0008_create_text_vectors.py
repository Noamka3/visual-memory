"""Vectors of the text of a video, and limits for the length of all vectors (docs/ARCHITECTURE.md, Section 6.6).

Existing rows stay as they are. The new rules are checked for them too, and the migration stops without
a change if one of them has a vector outside the limits.

Revision ID: 0008
Revises: 0007
"""

from alembic import op

revision = "0008"
down_revision = "0007"
branch_labels = None
depends_on = None

EARLIER_KINDS = "'speech', 'on-screen text', 'visual vectors'"
ALL_KINDS = f"{EARLIER_KINDS}, 'speech vectors', 'on-screen text vectors'"
VECTOR_KINDS = "'visual vectors', 'speech vectors', 'on-screen text vectors'"


def upgrade() -> None:
    allow_kinds(ALL_KINDS, VECTOR_KINDS)
    op.execute("""
        CREATE TABLE retrieval.text_vectors (
            run_id      bigint  NOT NULL,
            -- Of the text as the model saw it. The text itself is in the segments.
            text_sha256 text    NOT NULL,
            -- How many pieces the text was divided into. Empty if there would have been too many.
            piece_count integer,
            dimensions  integer NOT NULL,
            -- Empty if there is a problem. The text can still be found by its words.
            embedding   vector,
            problem     text,

            -- One vector for each different text, however many segments contain it.
            CONSTRAINT text_vectors_pkey PRIMARY KEY (run_id, text_sha256),
            -- With the size in the key, a run cannot contain vectors of two sizes.
            CONSTRAINT text_vectors_run_id_dimensions_fkey FOREIGN KEY (run_id, dimensions)
                REFERENCES retrieval.analysis_runs (id, dimensions) ON DELETE CASCADE,
            CONSTRAINT text_vectors_text_sha256_check CHECK (text_sha256 ~ '^[0-9a-f]{64}$'),
            CONSTRAINT text_vectors_dimensions_check CHECK (vector_dims(embedding) = dimensions),
            CONSTRAINT text_vectors_length_check CHECK (vector_norm(embedding) BETWEEN 1e-6 AND 1e6),
            CONSTRAINT text_vectors_problem_check CHECK (
                CASE
                    WHEN problem IS NULL THEN embedding IS NOT NULL AND piece_count IS NOT NULL AND piece_count >= 1
                    WHEN problem = 'NO_DIRECTION' THEN
                        embedding IS NULL AND piece_count IS NOT NULL AND piece_count >= 2
                    WHEN problem = 'TOO_LONG' THEN embedding IS NULL AND piece_count IS NULL
                    ELSE false
                END
            )
        )
    """)
    op.execute("REVOKE ALL ON TABLE retrieval.text_vectors FROM PUBLIC")
    # pgvector adds up squares in 32 bits. Far outside these limits its distances are wrong without an error.
    op.execute("""
        ALTER TABLE retrieval.picture_vectors
            ADD CONSTRAINT picture_vectors_length_check CHECK (vector_norm(embedding) BETWEEN 1e-6 AND 1e6)
    """)


def allow_kinds(kinds: str, vector_kinds: str) -> None:
    for table in ("analysis_runs", "job_analyses", "index_analyses"):
        op.execute(f"""
            ALTER TABLE retrieval.{table}
                DROP CONSTRAINT {table}_kind_check,
                ADD CONSTRAINT {table}_kind_check CHECK (kind IN ({kinds}))
        """)
    op.execute(f"""
        ALTER TABLE retrieval.analysis_runs
            DROP CONSTRAINT analysis_runs_dimensions_check,
            ADD CONSTRAINT analysis_runs_dimensions_check CHECK (
                (kind IN ({vector_kinds})) = (dimensions IS NOT NULL) AND dimensions > 0
            )
    """)


def downgrade() -> None:
    """Fails without a change if a job or an index mentions vectors of text, because 0007 does not know them."""
    allow_kinds(EARLIER_KINDS, "'visual vectors'")
    op.execute("ALTER TABLE retrieval.picture_vectors DROP CONSTRAINT picture_vectors_length_check")
    op.execute("DROP TABLE retrieval.text_vectors")
