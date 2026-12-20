from typing import Literal

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Service configuration, read from environment variables only.

    No env_file is configured on purpose: the repository's root .env holds credentials
    for other components and must not be loaded into this service.
    """

    model_config = SettingsConfigDict(frozen=True, extra="ignore")

    service_name: str = "ai-service"
    app_env: Literal["dev", "test"] = "dev"
