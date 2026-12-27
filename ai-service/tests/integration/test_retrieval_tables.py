"""The rules the database itself enforces on retrieval.index_jobs and retrieval.segments."""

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
