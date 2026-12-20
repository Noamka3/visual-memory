from typing import Literal

from pydantic import Field, SecretStr, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Service configuration, read from environment variables only.

    No env_file is configured on purpose: the repository's root .env holds credentials
    for other components and must not be loaded into this service.
    The database password is a SecretStr, so it is masked in repr, logs and errors.
    """

    model_config = SettingsConfigDict(frozen=True, extra="ignore")

    service_name: str = "ai-service"
    app_env: Literal["dev", "test"] = "dev"

    # Database connection (the service's own role; never the admin).
    db_host: str = "localhost"
    db_port: int = Field(default=5434, ge=1, le=65535)
    db_name: str = "visual_memory"
    ai_db_user: str = "ai_app"
    ai_db_password: SecretStr

    # Bounded timeouts and pool limits.
    db_connect_timeout_seconds: int = Field(default=3, ge=1, le=30)
    db_pool_timeout_seconds: float = Field(default=5.0, gt=0, le=30)
    db_pool_size: int = Field(default=5, ge=1, le=50)
    db_pool_max_overflow: int = Field(default=5, ge=0, le=50)
    db_readiness_statement_timeout_ms: int = Field(default=2000, ge=1, le=30000)

    @field_validator("ai_db_password")
    @classmethod
    def _password_must_not_be_blank(cls, value: SecretStr) -> SecretStr:
        if not value.get_secret_value().strip():
            raise ValueError("AI_DB_PASSWORD must not be blank")
        return value
