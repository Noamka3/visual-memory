import re
from collections.abc import Iterable
from pathlib import Path
from typing import Annotated, Literal, Self

from pydantic import Field, SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, NoDecode, SettingsConfigDict

from app.indexing.segmentation import check_segment_settings

# psycopg reads a connect timeout of 0 or less as "no timeout" (it then waits up to 130 s) and
# raises 1 to 2, so 2 is the smallest value that means what it says.
MIN_CONNECT_TIMEOUT_SECONDS = 2

# A name, an IPv4 address, or an IPv6 address in brackets. No port and no wildcard.
HOST_NAME = re.compile(r"[a-z0-9.-]+|\[[0-9a-f:.]+\]")


class Settings(BaseSettings):
    """Service configuration, read from environment variables only.

    No env_file is configured on purpose: the repository's root .env holds credentials
    for other components and must not be loaded into this service.

    The database password is a SecretStr, so a printed Settings object masks it. A rejected
    configuration is another matter: pydantic's error would quote the rejected input, which can be
    a secret typed into the wrong variable, or every setting when a rule across settings fails.
    hide_input_in_errors keeps the input out of the error's text, and so out of tracebacks and
    logs. The error object still carries it: errors() and json() return the input unless they are
    called with include_input=False.
    """

    model_config = SettingsConfigDict(frozen=True, extra="ignore", hide_input_in_errors=True)

    service_name: str = "ai-service"
    app_env: Literal["dev", "test"] = "dev"

    # Only requests for these host names are answered, whatever the port. A website could otherwise let its
    # own name point to this computer (DNS rebinding). Separated by commas; NoDecode, because it is no JSON.
    ai_service_allowed_hosts: Annotated[tuple[str, ...], NoDecode] = ("localhost", "127.0.0.1", "[::1]")

    # Database connection (the service's own role; never the admin).
    # 127.0.0.1 (not "localhost", which may resolve to several addresses) for local development;
    # in containers set DB_HOST to the database service name.
    db_host: str = "127.0.0.1"
    db_port: int = Field(default=5434, ge=1, le=65535)
    db_name: str = "visual_memory"
    ai_db_user: str = "ai_app"
    ai_db_password: SecretStr

    # Connection limits. The connect timeout applies to every connection, readiness probes
    # included; the pool settings apply to the pooled engines (the application and Alembic).
    db_connect_timeout_seconds: int = Field(default=2, ge=MIN_CONNECT_TIMEOUT_SECONDS, le=30)
    db_pool_timeout_seconds: float = Field(default=5.0, gt=0, le=30)
    db_pool_size: int = Field(default=5, ge=1, le=50)
    db_pool_max_overflow: int = Field(default=5, ge=0, le=50)

    # PostgreSQL stops an application query, or its wait for a lock, after this time. Migrations have no limit.
    db_statement_timeout_ms: int = Field(default=5000, ge=1, le=60000)

    # The background worker: how often in a row a job may be started without getting any further, how
    # often in all, and how long the worker waits before it looks again when no job is waiting.
    worker_enabled: bool = True
    worker_max_attempts: int = Field(default=3, ge=1, le=10)
    worker_max_total_attempts: int = Field(default=30, ge=1, le=1000)
    worker_idle_seconds: float = Field(default=1.0, gt=0, le=60)
    # Not a temporary directory: the system cleans those, and a deleted file no longer locks anything.
    worker_lock_dir: Path = Path.home() / ".local" / "state" / "visual-memory"

    # How long a job waits after a problem of the computer, for example a disk that does not answer.
    worker_retry_delay_seconds: float = Field(default=30.0, gt=0, le=600)

    # The backend's storage, only read here. A relative path starts at the working directory, ai-service/.
    video_storage_dir: Path = Path("../data/storage")

    # ffprobe and ffmpeg run only in containers of this image (docs/ARCHITECTURE.md, Section 6.7). The memory is
    # for one container, with the files it writes. The largest accepted pictures, 8192 x 4320, need 1.8 GB.
    decoder_image: str = "visual-memory-decoder:1"
    decoder_memory_bytes: int = Field(default=3 * 1024**3, ge=1024**3, multiple_of=1024**2)
    decoder_cpus: int = Field(default=4, ge=1, le=64)

    # ffprobe. The scan is for videos that do not state their length.
    ffprobe_timeout_seconds: float = Field(default=30.0, ge=1, le=300)
    ffprobe_scan_max_seconds: float = Field(default=300.0, ge=30, le=300)

    # ffmpeg takes the thumbnail in several short runs: the limit for one run, and for all together.
    ffmpeg_timeout_seconds: float = Field(default=20.0, ge=1, le=60)
    thumbnail_max_seconds: float = Field(default=60.0, ge=2, le=300)

    # The parts a video is divided into, in whole milliseconds. Starting values, to be compared with
    # others in Phase 4. The allowed range is in app.indexing.segmentation.
    segment_length_ms: int = 10_000
    segment_overlap_ms: int = 2000

    # The pictures kept as evidence. Changing one of these settings makes a job that is not finished
    # start its evidence anew.
    evidence_dir: Path = Path("../data/evidence")
    # Only these fit exactly into a second, which is the unit in which missing pictures are counted.
    evidence_look_ms: Literal[250, 500, 1000] = 500
    evidence_moving_ms: int = Field(default=2000, ge=500, le=30_000)
    evidence_still_ms: int = Field(default=1000, ge=250, le=30_000)
    evidence_max_side: int = Field(default=1280, ge=320, le=3840)
    # For a part of ten minutes of video: slower than real time means that something is wrong.
    evidence_part_timeout_seconds: float = Field(default=660, ge=10, le=3600)
    evidence_min_free_disk_bytes: int = Field(default=5_000_000_000, ge=0)

    # Readiness budget: the whole probe must finish well before the backend's read timeout (5 s).
    db_readiness_timeout_seconds: float = Field(default=3.0, gt=0, le=30)
    db_readiness_statement_timeout_ms: int = Field(default=1000, ge=1, le=30000)
    db_readiness_max_concurrency: int = Field(default=2, ge=1, le=10)

    @field_validator("ai_service_allowed_hosts", mode="before")
    @classmethod
    def _allowed_hosts_must_be_host_names(cls, value: str | Iterable[str]) -> tuple[str, ...]:
        entries = value.split(",") if isinstance(value, str) else value
        hosts = tuple(str(entry).strip().lower() for entry in entries)
        if not hosts or not all(HOST_NAME.fullmatch(host) for host in hosts):
            raise ValueError(
                "AI_SERVICE_ALLOWED_HOSTS must be a list of host names, separated by commas, "
                "without ports and wildcards"
            )
        return hosts

    @field_validator("ai_db_password")
    @classmethod
    def _password_must_not_be_blank(cls, value: SecretStr) -> SecretStr:
        if not value.get_secret_value().strip():
            raise ValueError("AI_DB_PASSWORD must not be blank")
        return value

    @model_validator(mode="after")
    def _readiness_budget_must_be_consistent(self) -> Self:
        if self.db_connect_timeout_seconds >= self.db_readiness_timeout_seconds:
            raise ValueError("DB_CONNECT_TIMEOUT_SECONDS must be shorter than DB_READINESS_TIMEOUT_SECONDS")
        if self.db_readiness_statement_timeout_ms >= self.db_readiness_timeout_seconds * 1000:
            raise ValueError("DB_READINESS_STATEMENT_TIMEOUT_MS must be shorter than DB_READINESS_TIMEOUT_SECONDS")
        return self

    @model_validator(mode="after")
    def _thumbnail_budget_must_leave_time_for_the_jpeg(self) -> Self:
        if self.thumbnail_max_seconds < 2 * self.ffmpeg_timeout_seconds:
            raise ValueError("THUMBNAIL_MAX_SECONDS must be at least twice FFMPEG_TIMEOUT_SECONDS")
        return self

    @model_validator(mode="after")
    def _attempt_limits_must_fit(self) -> Self:
        if self.worker_max_total_attempts < self.worker_max_attempts:
            raise ValueError("WORKER_MAX_TOTAL_ATTEMPTS must not be smaller than WORKER_MAX_ATTEMPTS")
        return self

    @model_validator(mode="after")
    def _segment_settings_must_make_sense(self) -> Self:
        check_segment_settings(self.segment_length_ms, self.segment_overlap_ms)
        return self
