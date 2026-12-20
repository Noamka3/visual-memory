import logging

from sqlalchemy import Engine, text
from sqlalchemy.exc import DBAPIError, SQLAlchemyError

logger = logging.getLogger(__name__)

DEFAULT_PROBE_SQL = "SELECT 1"


class DatabaseHealthCheck:
    """Database readiness probe with bounded duration.

    The total time is bounded by the pool acquisition timeout, the connect timeout and the
    statement timeout applied here. Failures are logged without credentials and reported as
    a plain boolean, so no error details reach API clients.
    """

    def __init__(self, engine: Engine, statement_timeout_ms: int, probe_sql: str = DEFAULT_PROBE_SQL) -> None:
        self._engine = engine
        self._statement_timeout_ms = statement_timeout_ms
        self._probe_sql = text(probe_sql)

    def is_ready(self) -> bool:
        try:
            with self._engine.connect() as connection:
                # Transaction-local: applies only to this probe, not to the pooled connection.
                connection.execute(
                    text("SELECT set_config('statement_timeout', :timeout, true)"),
                    {"timeout": f"{self._statement_timeout_ms}ms"},
                )
                connection.execute(self._probe_sql)
            return True
        except SQLAlchemyError as error:
            logger.warning("Database readiness check failed: %s", _describe(error))
            return False


def _describe(error: SQLAlchemyError) -> str:
    """Error class and SQLSTATE only: driver messages are not logged, so nothing sensitive leaks."""
    sqlstate = getattr(error.orig, "sqlstate", None) if isinstance(error, DBAPIError) else None
    return f"{type(error).__name__} (sqlstate={sqlstate})"
