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
    INSERT INTO segments (index_id, start_ms, end_ms, visual_embedding, transcript, ocr_text)
    VALUES (:index_id, :start_ms, :end_ms, :visual_embedding, :transcript, :ocr_text)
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


@pytest.fixture
def index_id(connection: Connection) -> int:
    """An index that segments can belong to."""
    its_job = job()
    connection.execute(INSERT_JOB, its_job)
    return add_index(connection, its_job)


def segment(index_id: int, **changes: object) -> dict[str, object]:
    """A valid segment, with the given values changed."""
    valid_segment = {
        "index_id": index_id,
        "start_ms": 0,
        "end_ms": 5000,
        "visual_embedding": None,
        "transcript": None,
        "ocr_text": None,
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
def test_an_invalid_time_range_is_rejected(
    connection: Connection, index_id: int, changes: dict[str, object], constraint: str
) -> None:
    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_SEGMENT, segment(index_id, **changes))

    assert violated_constraint(failure.value) == constraint


@pytest.mark.parametrize("column", ["index_id", "start_ms", "end_ms"])
def test_a_segment_needs_its_required_values(connection: Connection, index_id: int, column: str) -> None:
    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_SEGMENT, {**segment(index_id), column: None})

    assert missing_column(failure.value) == column


def test_an_index_cannot_have_the_same_segment_twice(connection: Connection, index_id: int) -> None:
    same_segment = segment(index_id)
    connection.execute(INSERT_SEGMENT, same_segment)

    with pytest.raises(IntegrityError) as failure:
        connection.execute(INSERT_SEGMENT, same_segment)

    assert violated_constraint(failure.value) == "segments_index_time_range_key"


def test_segments_of_one_index_may_overlap(connection: Connection, index_id: int) -> None:
    connection.execute(INSERT_SEGMENT, segment(index_id, start_ms=0, end_ms=5000))
    connection.execute(INSERT_SEGMENT, segment(index_id, start_ms=4000, end_ms=9000))


def test_two_indexes_of_one_video_can_have_the_same_times(connection: Connection) -> None:
    its_job = job()
    connection.execute(INSERT_JOB, its_job)

    for identity in ("first", "second"):
        connection.execute(INSERT_SEGMENT, segment(add_index(connection, its_job, identity=identity)))


def test_vectors_of_any_size_can_be_stored(connection: Connection, index_id: int) -> None:
    """The size depends on the model, which is chosen in Phase 3."""
    connection.execute(INSERT_SEGMENT, segment(index_id, visual_embedding="[1,2,3]"))
    connection.execute(INSERT_SEGMENT, segment(index_id, start_ms=1, visual_embedding="[1,2,3,4,5]"))

    sizes = connection.execute(text("SELECT vector_dims(visual_embedding) FROM segments ORDER BY 1")).scalars()

    assert list(sizes) == [3, 5]


@pytest.mark.parametrize("text_column", ["transcript", "ocr_text"])
def test_the_words_of_a_text_can_be_searched(connection: Connection, index_id: int, text_column: str) -> None:
    """PostgreSQL fills the search column by itself. 'simple' keeps words as they are, in any language."""
    search_column = {"transcript": "transcript_tsv", "ocr_text": "ocr_tsv"}[text_column]
    connection.execute(INSERT_SEGMENT, segment(index_id, **{text_column: "AVL Rotations סיבובים"}))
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


@pytest.mark.parametrize(
    "table", ["index_jobs", "segments", "thumbnails", "visual_evidence", "search_indexes", "active_indexes"]
)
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

SHA256 = "a" * 64
RUN = {
    "video_id": uuid4(),
    "video_sha256": SHA256,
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
TEXT_VECTOR_RUN = {"kind": "speech vectors", "dimensions": 3}


def add_row(connection: Connection, table: str, values: dict[str, object]) -> None:
    columns, places = ", ".join(values), ", ".join(f":{name}" for name in values)
    connection.execute(text(f"INSERT INTO {table} ({columns}) VALUES ({places})"), values)


def speech_of(its_job: dict[str, object]) -> dict[str, object]:
    return {"job_id": its_job["id"], "video_id": its_job["video_id"], "kind": "speech", "sound_track": 0}


def add_run(connection: Connection, **changes: object) -> int:
    add_row(connection, "analysis_runs", {**RUN, **changes})
    return connection.execute(text("SELECT max(id) FROM analysis_runs")).scalar_one()


def add_index(connection: Connection, its_job: dict[str, object], **changes: object) -> int:
    valid_index = {
        "video_id": its_job["video_id"],
        "job_id": its_job["id"],
        "video_sha256": SHA256,
        "identity": "made up",
        "is_simulated": False,
        "segment_length_ms": 5000,
        "segment_overlap_ms": 1000,
        "method_version": 1,
        "missing_picture_seconds": [],
    }
    add_row(connection, "search_indexes", {**valid_index, **changes})
    return connection.execute(text("SELECT max(id) FROM search_indexes")).scalar_one()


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
        ({"video_sha256": "ABC"}, "analysis_runs_video_sha256_check"),
        ({"model_name": " "}, "analysis_runs_model_check"),
        ({"model_version": ""}, "analysis_runs_model_check"),
        ({"dimensions": 3}, "analysis_runs_dimensions_check"),
        ({"kind": "visual vectors"}, "analysis_runs_dimensions_check"),
        ({"kind": "speech vectors"}, "analysis_runs_dimensions_check"),
        ({"kind": "on-screen text vectors"}, "analysis_runs_dimensions_check"),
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
        {"video_sha256": "b" * 64},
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
        (VECTOR_RUN, "picture_vectors", {"embedding": "[0,0,0]"}, "picture_vectors_length_check"),
        (VECTOR_RUN, "picture_vectors", {"embedding": "[1e-22,0,0]"}, "picture_vectors_length_check"),
        (VECTOR_RUN, "picture_vectors", {"embedding": "[1e20,0,0]"}, "picture_vectors_length_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"embedding": "[1,2]"}, "text_vectors_dimensions_check"),
        (
            TEXT_VECTOR_RUN,
            "text_vectors",
            {"embedding": "[1,2]", "dimensions": 2},
            "text_vectors_run_id_dimensions_fkey",
        ),
        ({}, "text_vectors", {}, "text_vectors_run_id_dimensions_fkey"),
        (TEXT_VECTOR_RUN, "text_vectors", {"embedding": "[0,0,0]"}, "text_vectors_length_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"embedding": "[1e-22,0,0]"}, "text_vectors_length_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"embedding": "[1e20,0,0]"}, "text_vectors_length_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"text_sha256": "ABC"}, "text_vectors_text_sha256_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"embedding": None}, "text_vectors_problem_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"piece_count": None}, "text_vectors_problem_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"piece_count": 0}, "text_vectors_problem_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"problem": "TOO_LONG"}, "text_vectors_problem_check"),
        (TEXT_VECTOR_RUN, "text_vectors", {"problem": "MAYBE", "embedding": None}, "text_vectors_problem_check"),
        (
            TEXT_VECTOR_RUN,
            "text_vectors",
            {"problem": "NO_DIRECTION", "embedding": None, "piece_count": 1},
            "text_vectors_problem_check",
        ),
    ],
)
def test_an_invalid_result_is_rejected(
    connection: Connection, run: dict[str, object], table: str, values: dict[str, object], constraint: str
) -> None:
    valid = {
        "spoken_parts": {"batch_number": 0, "position": 0, "start_ms": 5, "end_ms": 6, "text": "word"},
        "picture_texts": {"time_ms": 0, "lines": "[]"},
        "picture_vectors": {"time_ms": 0, "dimensions": 3, "embedding": "[1,2,3]"},
        "text_vectors": {
            "text_sha256": SHA256,
            "piece_count": 1,
            "dimensions": 3,
            "embedding": "[1,2,3]",
            "problem": None,
        },
    }[table]
    run_id = add_run(connection, **run)

    with pytest.raises(IntegrityError) as failure:
        add_row(connection, table, {"run_id": run_id, **valid, **values})

    assert violated_constraint(failure.value) == constraint


def test_a_run_goes_with_its_results_but_not_while_a_job_uses_it(connection: Connection) -> None:
    run_id = add_run(connection)
    add_row(connection, "picture_texts", {"run_id": run_id, "time_ms": 0, "lines": "[]"})
    its_job = job(video_id=RUN["video_id"])
    connection.execute(INSERT_JOB, its_job)
    add_row(connection, "job_analyses", {**speech_of(its_job), "run_id": run_id})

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
    its_job = job(video_id=RUN["video_id"])
    connection.execute(INSERT_JOB, its_job)
    run_id = add_run(connection) if has_run else None
    row = {**speech_of(its_job), "run_id": run_id, "outcome": outcome}

    if is_valid:
        add_row(connection, "job_analyses", row)
        return
    with pytest.raises(IntegrityError) as failure:
        add_row(connection, "job_analyses", row)
    assert violated_constraint(failure.value) == "job_analyses_outcome_check"


@pytest.mark.parametrize("difference", [{"kind": "on-screen text"}, {"sound_track": 1}, {"video_id": uuid4()}])
def test_a_job_can_only_refer_to_a_run_of_the_same_video_and_kind(
    connection: Connection, difference: dict[str, object]
) -> None:
    its_job = job(video_id=RUN["video_id"])
    connection.execute(INSERT_JOB, its_job)
    run_id = add_run(connection, **difference)

    with pytest.raises(IntegrityError) as failure:
        add_row(connection, "job_analyses", {**speech_of(its_job), "run_id": run_id})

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


# --- Search indexes --------------------------------------------------------------------------------


@pytest.fixture
def video_job(connection: Connection) -> dict[str, object]:
    its_job = job(video_id=RUN["video_id"])
    connection.execute(INSERT_JOB, its_job)
    return its_job


def index_analysis(index_id: int, run_id: int | None, **changes: object) -> dict[str, object]:
    valid = {
        "index_id": index_id,
        "kind": "speech",
        "sound_track": 0,
        "outcome": "COMPLETED",
        "run_id": run_id,
        "video_id": RUN["video_id"],
        "video_sha256": SHA256,
        "is_simulated": False,
    }
    return {**valid, **changes}


COMPLETE_RUN = {"batches_done": 2, "is_simulated": False}


@pytest.mark.parametrize(
    ("run", "values", "constraint"),
    [
        pytest.param({}, {}, None, id="a complete run of the same content"),
        pytest.param({"batches_done": 1}, {}, "index_analyses_run_id_fkey", id="a batch is missing"),
        pytest.param(
            {"batches_done": 1}, {"run_is_complete": False}, "index_analyses_complete_check", id="and that is admitted"
        ),
        pytest.param({"video_id": uuid4()}, {}, "index_analyses_run_id_fkey", id="another video"),
        pytest.param({"video_sha256": "b" * 64}, {}, "index_analyses_run_id_fkey", id="another content"),
        pytest.param({"video_sha256": None}, {}, "index_analyses_run_id_fkey", id="an old run of unknown content"),
        pytest.param({"kind": "on-screen text"}, {}, "index_analyses_run_id_fkey", id="another kind"),
        pytest.param({"sound_track": 1}, {}, "index_analyses_run_id_fkey", id="another track"),
        pytest.param({"is_simulated": True}, {}, "index_analyses_run_id_fkey", id="simulated in a real index"),
        pytest.param(
            {"is_simulated": True},
            {"is_simulated": True},
            "index_analyses_index_id_fkey",
            id="and that is admitted too",
        ),
        pytest.param({}, {"outcome": "NOT_AVAILABLE"}, "index_analyses_outcome_check", id="a run without a use"),
        pytest.param({}, {"run_id": None}, "index_analyses_outcome_check", id="completed without a run"),
        pytest.param({}, {"kind": "smell", "run_id": None}, "index_analyses_kind_check", id="unknown kind"),
    ],
)
def test_an_index_has_only_complete_runs_of_its_own_content(
    connection: Connection,
    video_job: dict[str, object],
    run: dict[str, object],
    values: dict[str, object],
    constraint: str | None,
) -> None:
    index_id = add_index(connection, video_job)
    row = index_analysis(index_id, add_run(connection, **{**COMPLETE_RUN, **run}))

    if constraint is None:
        add_row(connection, "index_analyses", {**row, **values})
        return
    with pytest.raises(IntegrityError) as failure:
        add_row(connection, "index_analyses", {**row, **values})
    assert violated_constraint(failure.value) == constraint


@pytest.mark.parametrize(
    ("changes", "constraint"),
    [
        ({}, "search_indexes_identity_key"),
        ({"identity": "other", "video_id": uuid4()}, "search_indexes_job_id_fkey"),
        ({"identity": "other", "video_sha256": "ABC"}, "search_indexes_video_sha256_check"),
        ({"identity": "other", "segment_overlap_ms": 5000}, "search_indexes_segments_check"),
    ],
)
def test_an_invalid_index_is_rejected(
    connection: Connection, video_job: dict[str, object], changes: dict[str, object], constraint: str
) -> None:
    add_index(connection, video_job)

    with pytest.raises(IntegrityError) as failure:
        add_index(connection, video_job, **changes)

    assert violated_constraint(failure.value) == constraint


def test_only_a_real_index_of_the_same_video_can_be_active(
    connection: Connection, video_job: dict[str, object]
) -> None:
    other_job = job()
    connection.execute(INSERT_JOB, other_job)
    real, simulated = (
        add_index(connection, video_job, identity=str(flag), is_simulated=flag) for flag in (False, True)
    )
    of_other_video = add_index(connection, other_job)
    active = {"video_id": video_job["video_id"], "index_id": real, "job_id": video_job["id"]}

    for refused, constraint in (
        ({"index_id": simulated}, "active_indexes_index_id_fkey"),
        ({"index_id": simulated, "is_simulated": True}, "active_indexes_real_check"),
        ({"index_id": of_other_video}, "active_indexes_index_id_fkey"),
        ({"job_id": other_job["id"]}, "active_indexes_job_id_fkey"),
    ):
        with pytest.raises(IntegrityError) as failure, connection.begin_nested():
            add_row(connection, "active_indexes", {**active, **refused})
        assert violated_constraint(failure.value) == constraint

    add_row(connection, "active_indexes", active)
    with pytest.raises(IntegrityError) as failure:
        add_row(connection, "active_indexes", active)
    assert violated_constraint(failure.value) == "active_indexes_pkey", "never two active indexes of one video"


def test_nothing_that_is_in_use_can_be_deleted(connection: Connection, video_job: dict[str, object]) -> None:
    run_id = add_run(connection, **COMPLETE_RUN)
    index_id = add_index(connection, video_job)
    add_row(connection, "index_analyses", index_analysis(index_id, run_id))
    connection.execute(INSERT_SEGMENT, segment(index_id))
    active = {"video_id": video_job["video_id"], "index_id": index_id, "job_id": video_job["id"]}
    add_row(connection, "active_indexes", active)

    for table in ("search_indexes", "analysis_runs", "index_jobs"):
        with pytest.raises(IntegrityError), connection.begin_nested():
            connection.execute(text(f"DELETE FROM {table}"))

    connection.execute(text("DELETE FROM active_indexes"))
    connection.execute(text("DELETE FROM search_indexes"))
    for table in ("segments", "index_analyses"):
        assert connection.execute(text(f"SELECT count(*) FROM {table}")).scalar_one() == 0


@pytest.mark.parametrize(
    ("outcome", "has_index", "is_valid"),
    [
        (None, True, True),
        ("PUBLISHED", True, True),
        ("NEWER_JOB_PUBLISHED", True, True),
        ("WOULD_LOSE_ANALYSIS", True, True),
        ("SIMULATED", True, True),
        ("NOTHING_ANALYSED", False, True),
        (None, False, False),
        ("PUBLISHED", False, False),
        ("NOTHING_ANALYSED", True, False),
        ("MAYBE", True, False),
    ],
)
def test_the_outcome_of_a_job_and_its_index_have_to_fit(
    connection: Connection, video_job: dict[str, object], outcome: str | None, has_index: bool, is_valid: bool
) -> None:
    index_id = add_index(connection, video_job) if has_index else None
    row = {"job_id": video_job["id"], "video_id": video_job["video_id"], "index_id": index_id, "outcome": outcome}

    if is_valid:
        add_row(connection, "job_indexes", row)
        return
    with pytest.raises(IntegrityError) as failure:
        add_row(connection, "job_indexes", row)
    assert violated_constraint(failure.value) == "job_indexes_outcome_check"


def test_the_database_numbers_the_jobs_in_the_order_in_which_they_arrive(connection: Connection) -> None:
    """Also if the clock went back between them."""
    first, second = job(created_at="2026-01-02T10:00:00Z"), job(created_at="2026-01-01T10:00:00Z")
    for new_job in (first, second):
        connection.execute(INSERT_JOB, new_job)

    in_order = connection.execute(text("SELECT id FROM index_jobs ORDER BY accepted_order")).scalars().all()
    assert in_order == [first["id"], second["id"]]

    with pytest.raises(DBAPIError, match="accepted_order"):
        add_row(connection, "index_jobs", {**job(), "accepted_order": 1})


# --- Vectors of text -------------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("piece_count", "embedding", "problem"),
    [(1, "[1,2,3]", None), (5, "[1,2,3]", None), (2, None, "NO_DIRECTION"), (None, None, "TOO_LONG")],
)
def test_a_text_has_a_vector_or_a_reason(
    connection: Connection, piece_count: int | None, embedding: str | None, problem: str | None
) -> None:
    row = {"run_id": add_run(connection, **TEXT_VECTOR_RUN), "text_sha256": SHA256, "dimensions": 3}
    row |= {"piece_count": piece_count, "embedding": embedding, "problem": problem}
    add_row(connection, "text_vectors", row)

    with pytest.raises(IntegrityError) as failure, connection.begin_nested():
        add_row(connection, "text_vectors", row)
    assert violated_constraint(failure.value) == "text_vectors_pkey", "a repeated save adds nothing"

    connection.execute(text("DELETE FROM analysis_runs"))
    assert connection.execute(text("SELECT count(*) FROM text_vectors")).scalar_one() == 0, "it goes with its run"
