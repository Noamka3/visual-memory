import pydantic
import pytest

from app.core.config import Settings

SECRET = "s3cret-value-that-must-never-appear"


def test_settings_use_defaults_when_only_the_password_is_set(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)

    settings = Settings()

    assert settings.app_env == "dev"
    assert settings.service_name == "ai-service"
    assert (settings.db_host, settings.db_port, settings.db_name) == ("localhost", 5434, "visual_memory")
    assert settings.ai_db_user == "ai_app"


def test_settings_read_values_from_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("DB_PORT", "6543")

    settings = Settings()

    assert settings.app_env == "test"
    assert settings.db_port == 6543
    assert settings.ai_db_password.get_secret_value() == SECRET


def test_settings_reject_unknown_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv("APP_ENV", "staging")

    with pytest.raises(pydantic.ValidationError):
        Settings()


def test_settings_require_the_database_password() -> None:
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
        ("DB_CONNECT_TIMEOUT_SECONDS", "0"),
        ("DB_POOL_TIMEOUT_SECONDS", "0"),
        ("DB_READINESS_STATEMENT_TIMEOUT_MS", "0"),
        ("DB_CONNECT_TIMEOUT_SECONDS", "999"),
    ],
)
def test_settings_reject_unbounded_timeouts(monkeypatch: pytest.MonkeyPatch, variable: str, value: str) -> None:
    monkeypatch.setenv("AI_DB_PASSWORD", SECRET)
    monkeypatch.setenv(variable, value)

    with pytest.raises(pydantic.ValidationError):
        Settings()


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
