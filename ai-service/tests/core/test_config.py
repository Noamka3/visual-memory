from pathlib import Path

import pydantic
import pytest

from app.core.config import Settings

SECRET = "s3cret-value-that-must-never-appear"


def test_settings_use_defaults_when_only_the_password_is_set(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)

    settings = Settings()

    assert settings.app_env == "dev"
    assert settings.service_name == "ai-service"
    assert (settings.db_host, settings.db_port, settings.db_name) == ("127.0.0.1", 5434, "visual_memory")
    assert settings.ai_db_user == "ai_app"


def test_settings_read_values_from_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("DB_PORT", "6543")

    settings = Settings()

    assert settings.app_env == "test"
    assert settings.db_port == 6543
    assert settings.ai_db_password.get_secret_value() == SECRET


def test_only_this_computer_is_an_allowed_host_by_default(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)

    assert Settings().ai_service_allowed_hosts == ("localhost", "127.0.0.1", "[::1]")


def test_allowed_hosts_are_read_as_a_list(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("AI_SERVICE_ALLOWED_HOSTS", " ai-service , Library.example,[::1]")

    assert Settings().ai_service_allowed_hosts == ("ai-service", "library.example", "[::1]")


@pytest.mark.parametrize(
    "hosts", ["", " ", ",", "localhost,", "*", "*.example", "localhost:8000", "http://localhost", "::1", "a b"]
)
def test_a_list_that_does_not_name_hosts_is_rejected(monkeypatch: pytest.MonkeyPatch, hosts: str) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("AI_SERVICE_ALLOWED_HOSTS", hosts)

    with pytest.raises(pydantic.ValidationError, match="AI_SERVICE_ALLOWED_HOSTS must be a list of host names"):
        Settings()


@pytest.mark.parametrize("hosts", [(), ("*",), ("*.example",), ("localhost:8000",), ("localhost", "")])
def test_a_list_given_in_code_is_checked_too(hosts: tuple[str, ...]) -> None:
    with pytest.raises(pydantic.ValidationError, match="AI_SERVICE_ALLOWED_HOSTS must be a list of host names"):
        Settings(ai_db_password=SECRET, ai_service_allowed_hosts=hosts)


def test_settings_reject_unknown_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("APP_ENV", "staging")

    with pytest.raises(pydantic.ValidationError):
        Settings()


def test_settings_require_the_database_password() -> None:
    with pytest.raises(pydantic.ValidationError, match="ai_db_password"):
        Settings()


def test_settings_never_read_a_dotenv_file(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    # Made-up files in a temporary folder and its parent, like ai-service/ below the repository's root .env.
    service_folder = tmp_path / "ai-service"
    service_folder.mkdir()
    for folder in (tmp_path, service_folder):
        (folder / ".env").write_text("AI_DB_PASSWORD=dotenv-placeholder-not-a-real-secret\n")
    monkeypatch.chdir(service_folder)

    with pytest.raises(pydantic.ValidationError, match="ai_db_password"):
        Settings()


@pytest.mark.parametrize("blank", ["", "   "])
def test_settings_reject_a_blank_database_password(monkeypatch: pytest.MonkeyPatch, blank: str) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", blank)

    with pytest.raises(pydantic.ValidationError, match="AI_DB_PASSWORD must not be blank"):
        Settings()


@pytest.mark.parametrize(
    ("variable", "value"),
    [
        pytest.param("DB_CONNECT_TIMEOUT_SECONDS", "0", id="connect timeout of 0, which psycopg reads as no timeout"),
        pytest.param("DB_CONNECT_TIMEOUT_SECONDS", "1", id="connect timeout of 1 s, which psycopg raises to 2 s"),
        pytest.param("DB_CONNECT_TIMEOUT_SECONDS", "31", id="connect timeout above the 30 s cap"),
        pytest.param("DB_READINESS_TIMEOUT_SECONDS", "0", id="readiness budget of zero"),
        pytest.param("DB_READINESS_TIMEOUT_SECONDS", "31", id="readiness budget above the 30 s cap"),
        pytest.param("DB_READINESS_STATEMENT_TIMEOUT_MS", "0", id="statement timeout of zero"),
        pytest.param("DB_READINESS_STATEMENT_TIMEOUT_MS", "30001", id="statement timeout above the 30 s cap"),
        pytest.param("DB_STATEMENT_TIMEOUT_MS", "0", id="query limit of zero, which PostgreSQL reads as no limit"),
        pytest.param("DB_STATEMENT_TIMEOUT_MS", "60001", id="query limit above the 60 s cap"),
        pytest.param("WORKER_MAX_ATTEMPTS", "0", id="worker that never tries"),
        pytest.param("WORKER_MAX_TOTAL_ATTEMPTS", "1001", id="nearly endless attempts"),
        pytest.param("WORKER_RETRY_DELAY_SECONDS", "0", id="retry without a delay"),
        pytest.param("DECODER_MEMORY_BYTES", "1072693248", id="decoder with less than 1 GB"),
        pytest.param("DECODER_MEMORY_BYTES", "3221225473", id="decoder memory that is no whole MB"),
        pytest.param("DECODER_CPUS", "0", id="decoder without a processor"),
        pytest.param("DECODER_CPUS", "65", id="decoder with too many processors"),
        pytest.param("FFPROBE_TIMEOUT_SECONDS", "0", id="no time for ffprobe"),
        pytest.param("FFPROBE_TIMEOUT_SECONDS", "301", id="ffprobe limit above the 300 s cap"),
        pytest.param("FFPROBE_SCAN_MAX_SECONDS", "29", id="scan limit below its fixed part of 30 s"),
        pytest.param("FFPROBE_SCAN_MAX_SECONDS", "301", id="scan limit above the 300 s cap"),
        pytest.param("FFMPEG_TIMEOUT_SECONDS", "0", id="no time for ffmpeg"),
        pytest.param("FFMPEG_TIMEOUT_SECONDS", "61", id="ffmpeg limit above the 60 s cap"),
        pytest.param("THUMBNAIL_MAX_SECONDS", "301", id="time for the thumbnail above the 300 s cap"),
        pytest.param("EVIDENCE_LOOK_MS", "750", id="looks that do not fit into a second"),
        pytest.param("EVIDENCE_MOVING_MS", "499", id="more than two kept pictures in a second"),
        pytest.param("EVIDENCE_STILL_MS", "0", id="every picture counts as still"),
        pytest.param("EVIDENCE_MAX_SIDE", "319", id="pictures on which nothing can be read"),
        pytest.param("EVIDENCE_MAX_SIDE", "3841", id="pictures above 4K"),
        pytest.param("EVIDENCE_PART_TIMEOUT_SECONDS", "9", id="too little time for a part"),
        pytest.param("EVIDENCE_MIN_FREE_DISK_BYTES", "-1", id="negative free space"),
        pytest.param("WORKER_IDLE_SECONDS", "0", id="worker that never rests"),
        pytest.param("DB_READINESS_MAX_CONCURRENCY", "0", id="no readiness probe allowed"),
        pytest.param("DB_POOL_TIMEOUT_SECONDS", "0", id="pool timeout of zero"),
        pytest.param("DB_POOL_TIMEOUT_SECONDS", "31", id="pool timeout above the 30 s cap"),
    ],
)
def test_settings_reject_limits_out_of_range(monkeypatch: pytest.MonkeyPatch, variable: str, value: str) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv(variable, value)

    with pytest.raises(pydantic.ValidationError) as error:
        Settings()

    # The setting's own bound rejected the value. The readiness-budget rule would also reject some of
    # these values, but it reports no field, so it cannot stand in for a missing bound.
    assert [failure["loc"] for failure in error.value.errors()] == [(variable.lower(),)]


def test_password_is_masked_in_repr_and_serialization(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)

    settings = Settings()

    assert SECRET not in repr(settings)
    assert SECRET not in str(settings)
    assert SECRET not in settings.model_dump_json()


def test_validation_errors_do_not_expose_the_password(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("DB_PORT", "not-a-port")

    with pytest.raises(pydantic.ValidationError) as error:
        Settings()

    assert SECRET not in str(error.value)
    assert SECRET not in repr(error.value)


def test_readiness_budget_defaults_fit_inside_the_backend_read_timeout(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)

    settings = Settings()

    assert settings.db_connect_timeout_seconds == 2
    assert settings.db_readiness_statement_timeout_ms == 1000
    assert settings.db_readiness_timeout_seconds == 3.0
    assert settings.db_readiness_max_concurrency == 2
    backend_read_timeout_seconds = 5  # backend: app.ai-service.read-timeout default
    assert settings.db_readiness_timeout_seconds < backend_read_timeout_seconds


@pytest.mark.parametrize(
    ("variable", "value", "message"),
    [
        ("DB_READINESS_TIMEOUT_SECONDS", "2", "DB_CONNECT_TIMEOUT_SECONDS must be shorter"),
        ("DB_READINESS_STATEMENT_TIMEOUT_MS", "3000", "DB_READINESS_STATEMENT_TIMEOUT_MS must be shorter"),
    ],
)
def test_settings_reject_an_inconsistent_readiness_budget(
    monkeypatch: pytest.MonkeyPatch, variable: str, value: str, message: str
) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv(variable, value)

    with pytest.raises(pydantic.ValidationError, match=message):
        Settings()


def test_database_host_is_configurable_for_containers(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("DB_HOST", "postgres")

    assert Settings().db_host == "postgres"


@pytest.mark.parametrize(("variable", "value"), [("FFMPEG_TIMEOUT_SECONDS", "31"), ("THUMBNAIL_MAX_SECONDS", "39")])
def test_the_time_for_a_thumbnail_must_be_enough_for_two_runs(
    monkeypatch: pytest.MonkeyPatch, variable: str, value: str
) -> None:
    """One run for a candidate, and one that is kept for the JPEG."""
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv(variable, value)

    with pytest.raises(pydantic.ValidationError, match="at least twice"):
        Settings()


@pytest.mark.parametrize(
    ("length", "overlap"),
    [
        pytest.param("1999", "0", id="too short"),
        pytest.param("60001", "0", id="too long"),
        pytest.param("10000", "-1", id="negative overlap"),
        pytest.param("10000", "5001", id="overlap of more than half"),
        pytest.param("10000.5", "2000", id="not a whole number of milliseconds"),
        pytest.param("10s", "2000", id="not a number"),
    ],
)
def test_segment_settings_that_make_no_sense_stop_the_start(
    monkeypatch: pytest.MonkeyPatch, length: str, overlap: str
) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("SEGMENT_LENGTH_MS", length)
    monkeypatch.setenv("SEGMENT_OVERLAP_MS", overlap)

    with pytest.raises(pydantic.ValidationError, match=r"(?i)segment"):
        Settings()


def test_segment_settings_are_whole_milliseconds(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    assert (Settings().segment_length_ms, Settings().segment_overlap_ms) == (10_000, 2000)

    monkeypatch.setenv("SEGMENT_LENGTH_MS", "2000")
    monkeypatch.setenv("SEGMENT_OVERLAP_MS", "1000")
    assert (Settings().segment_length_ms, Settings().segment_overlap_ms) == (2000, 1000)


def test_the_attempts_in_all_cannot_be_fewer_than_those_without_progress(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("WORKER_MAX_ATTEMPTS", "5")
    monkeypatch.setenv("WORKER_MAX_TOTAL_ATTEMPTS", "5")
    assert Settings().worker_max_total_attempts == 5

    monkeypatch.setenv("WORKER_MAX_TOTAL_ATTEMPTS", "4")
    with pytest.raises(pydantic.ValidationError, match="WORKER_MAX_TOTAL_ATTEMPTS"):
        Settings()
