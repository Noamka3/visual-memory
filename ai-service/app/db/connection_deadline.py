"""Client-side deadline for a blocking operation on an open database connection.

statement_timeout is enforced by the server, and a TCP connection whose peer has vanished
(half-open) never answers, so a blocking driver call can wait forever. Neither cancelling
the calling coroutine nor psycopg's query cancellation helps then: the first leaves the
thread blocked in the driver, the second needs a working path to the server.

At the deadline this guard shuts the connection's socket down. The blocked call returns at
once with an error, the thread is released, and the caller closes the connection.
"""

import logging
import os
import socket
import threading
from types import TracebackType
from typing import Self

logger = logging.getLogger(__name__)


class ConnectionDeadline:
    """Shuts down the socket behind ``fileno`` unless the guarded block ends within ``seconds``.

    The socket must stay open until the ``with`` block has exited: exiting waits for a timer that
    is already firing, so the guard never touches a descriptor that has been closed (and
    possibly reused by another socket).
    """

    def __init__(self, fileno: int, seconds: float) -> None:
        self._fileno = fileno
        self._lock = threading.Lock()
        self._finished = False
        self._expired = False
        self._timer = threading.Timer(max(seconds, 0.0), self._abort)
        self._timer.daemon = True

    @property
    def expired(self) -> bool:
        return self._expired

    def __enter__(self) -> Self:
        self._timer.start()
        return self

    def __exit__(
        self,
        exc_type: type[BaseException] | None,
        exc: BaseException | None,
        traceback: TracebackType | None,
    ) -> None:
        with self._lock:
            self._finished = True
        self._timer.cancel()
        self._timer.join()

    def _abort(self) -> None:
        with self._lock:
            if self._finished:
                return
            self._expired = True
            try:
                with socket.socket(fileno=os.dup(self._fileno)) as duplicate:
                    duplicate.shutdown(socket.SHUT_RDWR)
            except OSError as error:
                logger.debug("Could not shut down the connection socket: %s", type(error).__name__)
