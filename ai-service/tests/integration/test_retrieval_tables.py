"""The rules the database itself enforces on retrieval.index_jobs and retrieval.segments."""

import secrets
from collections.abc import Iterator
from uuid import uuid4

import pytest
from sqlalchemy import URL, Connection, Engine, create_engine, text
from sqlalchemy.exc import DBAPIError, IntegrityError

from app.db.engine import create_db_engine
from tests.integration.conftest import DATABASE_NAME, IsolatedDatabase

pytestmark = pytest.mark.integration

INSUFFICIENT_PRIVILEGE = "42501"

INSERT_JOB = text("""
    INSERT INTO index_jobs (id, video_id, storage_key, status, attempts, started_at, error_message, created_at)
    VALUES (:id, :video_id, :storage_key, :status, :attempts, :started_at, :error_message, :created_at)
""")

INSERT_SEGMENT = text("""
    INSERT INTO segments (video_id, start_ms, end_ms, visual_embedding, transcript, ocr_text, model_version)
    VALUES (:video_id, :start_ms, :end_ms, :visual_embedding, :transcript, :ocr_text, :model_version)
""")


@pytest.fixture(scope="module")
def ai_engine(migrated_database: IsolatedDatabase) -> Iterator[Engine]:
    engine = create_db_engine(migrated_database.ai_settings())
    yield engine
    engine.dispose()


@pytest.fixture
def connection(ai_engine: Engine) -> Iterator[Connection]:
    """Every test runs in a transaction that is rolled back: nothing persists."""
    with ai_engine.connect() as connection:
        transaction = connection.begin()
        yield connection
        transaction.rollback()


def job(**changes: object) -> dict[str, object]:
    """A valid waiting job, with the given values changed."""
    valid_job = {
        "id": uuid4(),
        "video_id": uuid4(),
        "storage_key": f"videos/{uuid4()}.mp4",
        "status": "QUEUED",
        "attempts": 0,
        "started_at": None,
        "error_message": None,
        "created_at": "2026-01-01T10:00:00Z",
    }
    return {**valid_job, **changes}


def segment(**changes: object) -> dict[str, object]:
    """A valid segment, with the given values changed."""
    valid_segment = {
        "video_id": uuid4(),
        "start_ms": 0,
        "end_ms": 5000,
        "visual_embedding": None,
        "transcript": None,
        "ocr_text": None,
        "model_version": "test",
    }
    return {**valid_segment, **changes}


def violated_constraint(error: IntegrityError) -> str | None:
    return error.orig.diag.constraint_name


def missing_column(error: IntegrityError) -> str | None:
    return error.orig.diag.column_name


@pytest.mark.parametrize("status", ["QUEUED", "RUNNING", "SUCCEEDED", "FAILED"])
def test_a_job_can_have_every_known_status(connection: Connection, status: str) -> None:
    connection.execute(INSERT_JOB, job(status=status, started_at="2026-01-01T10:00:01Z"))


@pytest.mark.parametrize(
    ("changes", "constraint"),
    [
        ({"status": "PENDING"}, "index_jobs_status_check"),
        ({"attempts": -1}, "index_jobs_attempts_check"),
        ({"status": "RUNNING", "started_at": None}, "index_jobs_running_started_check"),
        ({"error_message": "x" * 2001}, "index_jobs_error_message_check"),
        ({"storage_key": "../secret.mp4"}, "index_jobs_storage_key_check"),
        ({"storage_key": f"videos/{uuid4()}.exe"}, "index_jobs_storage_key_check"),
    ],
)
def test_an_invalid_job_is_rejected(connection: Connection, changes: dict[str, object], constraint: str) -> None:
    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_JOB, job(**changes))

    assert violated_constraint(failure.value) == constraint


@pytest.mark.parametrize("column", ["id", "video_id", "storage_key", "status", "attempts", "created_at"])
def test_a_job_needs_its_required_values(connection: Connection, column: str) -> None:
    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_JOB, job(**{column: None}))

    assert missing_column(failure.value) == column


@pytest.mark.parametrize("duration_ms", [0, -1])
def test_a_duration_must_be_positive(connection: Connection, duration_ms: int) -> None:
    connection.execute(INSERT_JOB, job())

    with pytest.raises(IntegrityError) as failure:
        connection.execute(text("UPDATE index_jobs SET duration_ms = :duration_ms"), {"duration_ms": duration_ms})

    assert violated_constraint(failure.value) == "index_jobs_duration_ms_check"


def test_only_a_waiting_job_has_a_retry_time(connection: Connection) -> None:
    connection.execute(INSERT_JOB, job(status="FAILED"))

    with pytest.raises(IntegrityError) as failure:
        connection.execute(text("UPDATE index_jobs SET retry_at = now()"))

    assert violated_constraint(failure.value) == "index_jobs_retry_at_check"


def test_the_same_job_cannot_be_stored_twice(connection: Connection) -> None:
    same_job = job()
    connection.execute(INSERT_JOB, same_job)

    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_JOB, same_job)

    assert violated_constraint(failure.value) == "index_jobs_pkey"


@pytest.mark.parametrize(
    ("changes", "constraint"),
    [
        ({"start_ms": -1}, "segments_time_range_check"),
        ({"start_ms": 5000, "end_ms": 5000}, "segments_time_range_check"),
        ({"start_ms": 6000, "end_ms": 5000}, "segments_time_range_check"),
    ],
)
def test_an_invalid_time_range_is_rejected(connection: Connection, changes: dict[str, object], constraint: str) -> None:
    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_SEGMENT, segment(**changes))

    assert violated_constraint(failure.value) == constraint


@pytest.mark.parametrize("column", ["video_id", "start_ms", "end_ms", "model_version"])
def test_a_segment_needs_its_required_values(connection: Connection, column: str) -> None:
    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_SEGMENT, segment(**{column: None}))

    assert missing_column(failure.value) == column


def test_a_video_cannot_have_the_same_segment_twice(connection: Connection) -> None:
    same_segment = segment()
    connection.execute(INSERT_SEGMENT, same_segment)

    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_SEGMENT, same_segment)

    assert violated_constraint(failure.value) == "segments_video_time_range_key"


def test_segments_of_one_video_may_overlap(connection: Connection) -> None:
    video_id = uuid4()

    connection.execute(INSERT_SEGMENT, segment(video_id=video_id, start_ms=0, end_ms=5000))
    connection.execute(INSERT_SEGMENT, segment(video_id=video_id, start_ms=4000, end_ms=9000))


def test_vectors_of_any_size_can_be_stored(connection: Connection) -> None:
    """The size depends on the model, which is chosen in Phase 3."""
    connection.execute(INSERT_SEGMENT, segment(visual_embedding="[1,2,3]"))
    connection.execute(INSERT_SEGMENT, segment(visual_embedding="[1,2,3,4,5]"))

    sizes = connection.execute(text("SELECT vector_dims(visual_embedding) FROM segments ORDER BY 1")).scalars()

    assert list(sizes) == [3, 5]


@pytest.mark.parametrize("text_column", ["transcript", "ocr_text"])
def test_the_words_of_a_text_can_be_searched(connection: Connection, text_column: str) -> None:
    """PostgreSQL fills the search column by itself. 'simple' keeps words as they are, in any language."""
    search_column = {"transcript": "transcript_tsv", "ocr_text": "ocr_tsv"}[text_column]
    connection.execute(INSERT_SEGMENT, segment(**{text_column: "AVL Rotations סיבובים"}))
    count_matches = text(f"SELECT count(*) FROM segments WHERE {search_column} @@ to_tsquery('simple', :word)")

    def matches(word: str) -> int:
        return connection.execute(count_matches, {"word": word}).scalar_one()

    assert matches("rotations") == 1
    assert matches("סיבובים") == 1
    assert matches("rotation") == 0


INSERT_THUMBNAIL = text("INSERT INTO thumbnails (job_id, jpeg) VALUES (:job_id, :jpeg)")


def test_a_thumbnail_has_at_most_one_million_bytes(connection: Connection) -> None:
    """The last line of defence: the service itself refuses larger ones before."""
    largest, too_large, empty = job(), job(), job()
    for new_job in (largest, too_large, empty):
        connection.execute(INSERT_JOB, new_job)
    connection.execute(INSERT_THUMBNAIL, {"job_id": largest["id"], "jpeg": bytes(1_000_000)})

    for refused, content in ((too_large, bytes(1_000_001)), (empty, b"")):
        with pytest.raises(IntegrityError) as failure, connection.begin_nested():
            connection.execute(INSERT_THUMBNAIL, {"job_id": refused["id"], "jpeg": content})
        assert violated_constraint(failure.value) == "thumbnails_jpeg_size_check"


def test_a_thumbnail_belongs_to_a_job_and_goes_with_it(connection: Connection) -> None:
    with pytest.raises(IntegrityError) as failure, connection.begin_nested():
        connection.execute(INSERT_THUMBNAIL, {"job_id": uuid4(), "jpeg": b"x"})
    assert violated_constraint(failure.value) == "thumbnails_job_id_fkey"

    with_thumbnail = job()
    connection.execute(INSERT_JOB, with_thumbnail)
    connection.execute(INSERT_THUMBNAIL, {"job_id": with_thumbnail["id"], "jpeg": b"x"})
    connection.execute(text("DELETE FROM index_jobs"))
    assert connection.execute(text("SELECT count(*) FROM thumbnails")).scalar_one() == 0


INSERT_EVIDENCE = text("""
    INSERT INTO visual_evidence (job_id, time_ms, observed_until_ms, width, height, size_bytes)
    VALUES (:job_id, :time_ms, :observed_until_ms, :width, :height, :size_bytes)
""")


@pytest.mark.parametrize(
    ("changes", "constraint"),
    [
        ({"time_ms": -1}, "visual_evidence_time_check"),
        ({"observed_until_ms": 500}, "visual_evidence_time_check"),
        ({"width": 0}, "visual_evidence_size_check"),
        ({"size_bytes": 0}, "visual_evidence_size_check"),
        ({"job_id": uuid4()}, "visual_evidence_job_id_fkey"),
    ],
)
def test_invalid_evidence_is_rejected(connection: Connection, changes: dict[str, object], constraint: str) -> None:
    its_job = job()
    connection.execute(INSERT_JOB, its_job)
    valid = {
        "job_id": its_job["id"],
        "time_ms": 500,
        "observed_until_ms": 900,
        "width": 1,
        "height": 1,
        "size_bytes": 1,
    }
    connection.execute(INSERT_EVIDENCE, {**valid, "time_ms": 0})

    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_EVIDENCE, {**valid, **changes})

    assert violated_constraint(failure.value) == constraint


def test_the_progress_of_the_evidence_needs_its_settings(connection: Connection) -> None:
    connection.execute(INSERT_JOB, job())

    with pytest.raises(IntegrityError) as failure:
        connection.execute(text("UPDATE index_jobs SET evidence_until_ms = 5"))

    assert violated_constraint(failure.value) == "index_jobs_evidence_check"


@pytest.mark.parametrize("table", ["index_jobs", "segments", "thumbnails", "visual_evidence"])
def test_the_backend_role_cannot_read_the_tables(migrated_database: IsolatedDatabase, table: str) -> None:
    backend_url = URL.create(
        "postgresql+psycopg",
        username="backend_app",
        password=migrated_database.backend_password,
        host=migrated_database.host,
        port=migrated_database.port,
        database=DATABASE_NAME,
    )
    engine = create_engine(backend_url)
    try:
        with engine.connect() as connection, pytest.raises(DBAPIError) as failure:
            connection.execute(text(f"SELECT * FROM retrieval.{table}"))
    finally:
        engine.dispose()

    assert failure.value.orig.sqlstate == INSUFFICIENT_PRIVILEGE


# --- Analysis --------------------------------------------------------------------------------------

RUN = {
    "video_id": uuid4(),
    "kind": "speech",
    "sound_track": 0,
    "source": "video=a",
    "model_name": "model",
    "model_version": "1",
    "model_settings": "",
    "is_simulated": True,
    "method": "batch=1",
    "dimensions": None,
    "batch_count": 2,
    "batches_done": 0,
}
VECTOR_RUN = {"kind": "visual vectors", "dimensions": 3}


def add_row(connection: Connection, table: str, values: dict[str, object]) -> None:
    columns, places = ", ".join(values), ", ".join(f":{name}" for name in values)
    connection.execute(text(f"INSERT INTO {table} ({columns}) VALUES ({places})"), values)


def add_run(connection: Connection, **changes: object) -> int:
    add_row(connection, "analysis_runs", {**RUN, **changes})
    return connection.execute(text("SELECT max(id) FROM analysis_runs")).scalar_one()


@pytest.mark.parametrize(
    ("changes", "constraint"),
    [
        ({}, "analysis_runs_identity_key"),
        ({"kind": "smell"}, "analysis_runs_kind_check"),
        ({"sound_track": -1}, "analysis_runs_sound_track_check"),
        ({"source": "x" * 301}, "analysis_runs_length_check"),
        ({"model_name": "x" * 101}, "analysis_runs_length_check"),
        ({"model_version": "x" * 101}, "analysis_runs_length_check"),
        ({"model_settings": "ש" * 501}, "analysis_runs_length_check"),
        ({"method": "x" * 201}, "analysis_runs_length_check"),
        ({"model_name": " "}, "analysis_runs_model_check"),
        ({"model_version": ""}, "analysis_runs_model_check"),
        ({"dimensions": 3}, "analysis_runs_dimensions_check"),
        ({"kind": "visual vectors"}, "analysis_runs_dimensions_check"),
        ({"kind": "visual vectors", "dimensions": 0}, "analysis_runs_dimensions_check"),
        ({"source": "other", "batch_count": 0}, "analysis_runs_batches_check"),
        ({"source": "other", "batches_done": 3}, "analysis_runs_batches_check"),
    ],
)
def test_an_invalid_run_is_rejected(connection: Connection, changes: dict[str, object], constraint: str) -> None:
    add_run(connection)

    with pytest.raises(IntegrityError) as failure:
        add_run(connection, **changes)

    assert violated_constraint(failure.value) == constraint


@pytest.mark.parametrize(
    "difference",
    [
        {"video_id": uuid4()},
        {"kind": "on-screen text"},
        {"sound_track": 1},
        {"source": "video=b"},
        {"model_name": "other"},
        {"model_version": "2"},
        {"model_settings": "language=he"},
        {"is_simulated": False},
        {"method": "batch=2"},
    ],
)
def test_every_part_of_the_identity_makes_another_run(connection: Connection, difference: dict[str, object]) -> None:
    assert add_run(connection) != add_run(connection, **difference)


def test_vectors_of_another_size_make_another_run(connection: Connection) -> None:
    assert add_run(connection, **VECTOR_RUN) != add_run(connection, **{**VECTOR_RUN, "dimensions": 4})


def test_the_longest_identity_fits_into_the_index(connection: Connection) -> None:
    """Random letters, because PostgreSQL would compress repeated ones."""
    letters = secrets.token_hex(1000)
    longest = {"model_name": 100, "model_version": 100, "method": 200, "source": 300, "model_settings": 1000}
    add_run(connection, **{column: letters[:length] for column, length in longest.items()})


@pytest.mark.parametrize(
    ("run", "table", "values", "constraint"),
    [
        ({}, "spoken_parts", {"end_ms": 5}, "spoken_parts_time_check"),
        ({}, "spoken_parts", {"start_ms": -1}, "spoken_parts_time_check"),
        ({}, "spoken_parts", {"text": " "}, "spoken_parts_text_check"),
        ({}, "spoken_parts", {"position": -1}, "spoken_parts_order_check"),
        ({}, "spoken_parts", {"run_id": -1}, "spoken_parts_run_id_fkey"),
        ({}, "picture_texts", {"lines": "{}"}, "picture_texts_lines_check"),
        ({}, "picture_texts", {"time_ms": -1}, "picture_texts_time_check"),
        (VECTOR_RUN, "picture_vectors", {"embedding": "[1,2]"}, "picture_vectors_dimensions_check"),
        (
            VECTOR_RUN,
            "picture_vectors",
            {"embedding": "[1,2]", "dimensions": 2},
            "picture_vectors_run_id_dimensions_fkey",
        ),
        ({}, "picture_vectors", {}, "picture_vectors_run_id_dimensions_fkey"),
    ],
)
def test_an_invalid_result_is_rejected(
    connection: Connection, run: dict[str, object], table: str, values: dict[str, object], constraint: str
) -> None:
    valid = {
        "spoken_parts": {"batch_number": 0, "position": 0, "start_ms": 5, "end_ms": 6, "text": "word"},
        "picture_texts": {"time_ms": 0, "lines": "[]"},
        "picture_vectors": {"time_ms": 0, "dimensions": 3, "embedding": "[1,2,3]"},
    }[table]
    run_id = add_run(connection, **run)

    with pytest.raises(IntegrityError) as failure:
        add_row(connection, table, {"run_id": run_id, **valid, **values})

    assert violated_constraint(failure.value) == constraint


def test_a_run_goes_with_its_results_but_not_while_a_job_uses_it(connection: Connection) -> None:
    run_id = add_run(connection)
    add_row(connection, "picture_texts", {"run_id": run_id, "time_ms": 0, "lines": "[]"})
    its_job = job()
    connection.execute(INSERT_JOB, its_job)
    add_row(connection, "job_analyses", {"job_id": its_job["id"], "kind": "speech", "sound_track": 0, "run_id": run_id})

    with pytest.raises(IntegrityError) as failure, connection.begin_nested():
        connection.execute(text("DELETE FROM analysis_runs"))
    assert violated_constraint(failure.value) == "job_analyses_run_id_fkey"

    connection.execute(text("DELETE FROM index_jobs"))
    assert connection.execute(text("SELECT count(*) FROM job_analyses")).scalar_one() == 0
    connection.execute(text("DELETE FROM analysis_runs"))
    assert connection.execute(text("SELECT count(*) FROM picture_texts")).scalar_one() == 0


@pytest.mark.parametrize(
    ("outcome", "has_run", "is_valid"),
    [
        (None, True, True),
        ("COMPLETED", True, True),
        ("NOT_AVAILABLE", False, True),
        ("NOTHING_TO_ANALYSE", False, True),
        (None, False, False),
        ("COMPLETED", False, False),
        ("NOT_AVAILABLE", True, False),
        ("NOTHING_TO_ANALYSE", True, False),
        ("MAYBE", True, False),
        ("MAYBE", False, False),
    ],
)
def test_an_outcome_and_a_run_have_to_fit(
    connection: Connection, outcome: str | None, has_run: bool, is_valid: bool
) -> None:
    its_job = job()
    connection.execute(INSERT_JOB, its_job)
    run_id = add_run(connection) if has_run else None
    row = {"job_id": its_job["id"], "kind": "speech", "sound_track": 0, "run_id": run_id, "outcome": outcome}

    if is_valid:
        add_row(connection, "job_analyses", row)
        return
    with pytest.raises(IntegrityError) as failure:
        add_row(connection, "job_analyses", row)
    assert violated_constraint(failure.value) == "job_analyses_outcome_check"


@pytest.mark.parametrize("difference", [{"kind": "on-screen text"}, {"sound_track": 1}])
def test_a_job_can_only_refer_to_a_run_of_the_same_kind(connection: Connection, difference: dict[str, object]) -> None:
    its_job = job()
    connection.execute(INSERT_JOB, its_job)
    run_id = add_run(connection, **difference)

    with pytest.raises(IntegrityError) as failure:
        add_row(
            connection, "job_analyses", {"job_id": its_job["id"], "kind": "speech", "sound_track": 0, "run_id": run_id}
        )

    assert violated_constraint(failure.value) == "job_analyses_run_id_fkey"


@pytest.mark.parametrize(
    ("change", "constraint"),
    [
        ("attempts_without_progress = 2", "index_jobs_progress_check"),
        ("attempts_without_progress = -1", "index_jobs_progress_check"),
        ("video_sha256 = 'ABC'", "index_jobs_video_sha256_check"),
    ],
)
def test_the_new_values_of_a_job_are_checked(connection: Connection, change: str, constraint: str) -> None:
    connection.execute(INSERT_JOB, job(attempts=1))

    with pytest.raises(IntegrityError) as failure:
        connection.execute(text(f"UPDATE index_jobs SET {change}"))

    assert violated_constraint(failure.value) == constraint
