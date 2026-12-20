import logging
import threading
import time
from collections.abc import Callable
from typing import Any

import psycopg

from app.core.config import Settings
from app.db.connection_deadline import ConnectionDeadline
from app.db.engine import readiness_connection_parameters

logger = logging.getLogger(__name__)

DEFAULT_PROBE_SQL = "SELECT 1"


class DatabaseHealthCheck:
    """Database readiness probe with a bounded duration and bounded resource use.

    Each probe opens its own short-lived connection (no pool): it never waits behind
    application load, never reuses a stale or half-open pooled connection, and can be
    aborted safely. Time limits:

    - connect: psycopg's connect timeout, per resolved address (DNS resolution itself is
      bounded only by the operating system's resolver);
    - after connect: the remaining readiness budget, enforced on the socket by
      ConnectionDeadline; slow statements are also stopped by the server (statement_timeout).

    At most ``max_concurrency`` probes run at once; further calls fail fast instead of
    holding more threads and connections. Failures are logged without credentials or
    driver messages and reported as a plain boolean.
    """

    def __init__(
        self,
        connect: Callable[[], psycopg.Connection[Any]],
        deadline_seconds: float,
        max_concurrency: int,
        probe_sql: str = DEFAULT_PROBE_SQL,
    ) -> None:
        self._connect = connect
        self._deadline_seconds = deadline_seconds
        self._slots = threading.BoundedSemaphore(max_concurrency)
        self._probe_sql = probe_sql

    def is_ready(self) -> bool:
        if not self._slots.acquire(blocking=False):
            logger.warning("Database readiness check rejected: concurrency limit reached")
            return False
        try:
            return self._probe()
        finally:
            self._slots.release()

    def _probe(self) -> bool:
        started = time.monotonic()
        try:
            connection = self._connect()
        except psycopg.Error as error:
            return _failed(_describe(error))
        try:
            remaining = self._deadline_seconds - (time.monotonic() - started)
            if remaining <= 0:
                return _failed("deadline exceeded while connecting")
            deadline = ConnectionDeadline(connection.fileno(), remaining)
            try:
                with deadline:
                    connection.execute(self._probe_sql)
            except psycopg.Error as error:
                return _failed("deadline exceeded" if deadline.expired else _describe(error))
            return True
        finally:
            connection.close()


def create_database_health_check(settings: Settings, probe_sql: str = DEFAULT_PROBE_SQL) -> DatabaseHealthCheck:
    parameters = readiness_connection_parameters(settings)
    return DatabaseHealthCheck(
        connect=lambda: psycopg.connect(**parameters),
        deadline_seconds=settings.db_readiness_timeout_seconds,
        max_concurrency=settings.db_readiness_max_concurrency,
        probe_sql=probe_sql,
    )


def _failed(reason: str) -> bool:
    logger.warning("Database readiness check failed: %s", reason)
    return False


def _describe(error: psycopg.Error) -> str:
    """Error class and SQLSTATE only: driver messages are not logged, so nothing sensitive leaks."""
    return f"{type(error).__name__} (sqlstate={error.sqlstate})"
