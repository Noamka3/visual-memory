"""PostgreSQL quotes a row that it refuses. Its server log must not contain what is said or shown in a video.

Every row here is refused by the real rules of the tables, and the log of the real server is searched.
"""

import time
from collections.abc import Callable
from uuid import uuid4

import pytest
from sqlalchemy import Connection, Engine, Executable, Text, bindparam, create_engine, insert, text
from sqlalchemy.exc import DBAPIError
from sqlalchemy.orm import Session, sessionmaker

from app.db.models import IndexJobRow, PictureTextRow, SegmentRow, SpokenPartRow, TextVectorRow
from tests.integration.conftest import DATABASE_NAME, IsolatedDatabase, run_bootstrap, started_database
from tests.integration.worker_helpers import NOON

pytestmark = pytest.mark.integration

LOG_LIMIT_SECONDS = 5
REFUSED_ROW = "INSERT INTO retrieval.spoken_parts VALUES (1, 0, 0, 9, 1, :words)"
# The last three are the defaults of PostgreSQL: no query is logged that did not fail, and no values are.
SETTINGS = {
    "log_error_verbosity": "terse",
    "log_parameter_max_length_on_error": "0",
    "log_min_duration_statement": "-1",
    "log_statement": "none",
}


def refused_spoken_part(words: str) -> Executable:
    return insert(SpokenPartRow).values(run_id=1, batch_number=0, position=0, start_ms=9, end_ms=1, text=words)


def refused_picture_text(words: str) -> Executable:
    return insert(PictureTextRow).values(run_id=1, time_ms=-1, lines=[{"text": words, "confidence": 1}])


def picture_text_that_is_no_valid_json(words: str) -> Executable:
    """PostgreSQL cannot store a NUL character. This is a data error and not a broken rule."""
    return insert(PictureTextRow).values(run_id=1, time_ms=1, lines=[{"text": f"{words}\0", "confidence": 1}])


def refused_segment(words: str) -> Executable:
    return insert(SegmentRow).values(index_id=1, start_ms=9, end_ms=1, transcript=words, ocr_text=words)


def refused_job(words: str) -> Executable:
    job = {"id": uuid4(), "video_id": uuid4(), "storage_key": words, "status": "QUEUED", "created_at": NOON}
    return insert(IndexJobRow).values(job)


def refused_vector(words: str) -> Executable:
    """The fingerprint of a text is as private as the text. Here it holds the words themselves."""
    return insert(TextVectorRow).values(run_id=1, text_sha256=words, piece_count=1, dimensions=1, embedding=[1.0])


def failing_query(words: str) -> Executable:
    return text("SELECT 1 / 0, :words").bindparams(bindparam("words", words, Text))


def server_log(database: IsolatedDatabase, admin: Connection) -> str:
    """Everything up to now. A last, recognizable error shows that the log has got this far."""
    end = f"end-of-log-{uuid4().hex}"
    with pytest.raises(DBAPIError):
        admin.execute(text(f"SELECT CAST('{end}' AS integer)"))
    deadline = time.monotonic() + LOG_LIMIT_SECONDS
    while True:
        log = b"".join(database.container.get_logs()).decode()
        if end in log:
            return log
        assert time.monotonic() < deadline, "the log of the database did not arrive in time"
        time.sleep(0.05)


@pytest.fixture
def admin(migrated_database: IsolatedDatabase) -> Connection:
    engine = create_engine(migrated_database.admin_url(), isolation_level="AUTOCOMMIT")
    with engine.connect() as connection:
        yield connection
    engine.dispose()


@pytest.mark.parametrize(
    "refused",
    [
        refused_spoken_part,
        refused_picture_text,
        picture_text_that_is_no_valid_json,
        refused_segment,
        refused_job,
        refused_vector,
        failing_query,
    ],
)
def test_a_refused_row_is_logged_without_its_content(
    migrated_database: IsolatedDatabase,
    sessions: sessionmaker[Session],
    admin: Connection,
    refused: Callable[[str], Executable],
) -> None:
    words = f"private-{uuid4().hex}"
    with pytest.raises(DBAPIError) as failure, sessions.begin() as session:
        session.execute(refused(words))

    log = server_log(migrated_database, admin)

    # Without this, a row that never reached the server would pass.
    assert failure.value.orig.diag.message_primary in log
    assert words not in log


def test_without_the_setting_the_row_is_in_the_log(migrated_database: IsolatedDatabase, admin: Connection) -> None:
    """Shows that the test above looks at the right log, and that the setting is what protects it."""
    words = f"made-up-{uuid4().hex}"
    admin.execute(text("SET log_error_verbosity = 'default'"))
    with pytest.raises(DBAPIError):
        admin.execute(text(REFUSED_ROW), {"words": words})

    assert words in server_log(migrated_database, admin)


def settings_seen_by(engine: Engine) -> dict[str, str]:
    with engine.connect() as connection:
        return {name: connection.scalar(text("SELECT current_setting(:name)"), {"name": name}) for name in SETTINGS}


def engines_of_every_user(database: IsolatedDatabase) -> list[Engine]:
    admin_url = database.admin_url()
    return [
        create_engine(admin_url),
        create_engine(admin_url.set(username="ai_app", password=database.ai_password)),
        create_engine(admin_url.set(username="backend_app", password=database.backend_password)),
    ]


def test_every_new_connection_has_the_setting_and_no_service_can_change_it() -> None:
    """A connection that is open while the setting changes keeps the old one, so a service has to be restarted."""
    with started_database() as database:
        admin, *services = engines_of_every_user(database)
        with admin.connect().execution_options(isolation_level="AUTOCOMMIT") as changer:
            changer.execute(text(f"ALTER DATABASE {DATABASE_NAME} RESET log_error_verbosity"))
        with services[0].connect() as opened_before:
            for _ in range(2):
                run_bootstrap(database.container, database.admin_user)
            still_old = opened_before.scalar(text("SHOW log_error_verbosity"))
        for engine in (admin, *services):
            engine.dispose()

        assert still_old == "default"
        assert [settings_seen_by(engine) for engine in (admin, *services)] == [SETTINGS] * 3
        for engine in services:
            with pytest.raises(DBAPIError, match="permission denied"), engine.connect() as connection:
                connection.execute(text("SET log_error_verbosity = 'default'"))
        for engine in (admin, *services):
            engine.dispose()
