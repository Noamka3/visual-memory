"""ConnectionDeadline on a local socket pair: deterministic, no database or network needed."""

import socket
import threading
import time
from collections.abc import Callable, Iterator

import pytest

from app.db.connection_deadline import ConnectionDeadline

DEADLINE_SECONDS = 0.3
UPPER_BOUND_SECONDS = 1.5


@pytest.fixture
def socket_pair() -> Iterator[tuple[socket.socket, socket.socket]]:
    client, server = socket.socketpair()
    yield client, server
    client.close()
    server.close()


def is_shut_down(sock: socket.socket) -> bool:
    """A shut-down socket reads EOF at once; an intact idle one would block (BlockingIOError)."""
    sock.setblocking(False)
    try:
        return sock.recv(1, socket.MSG_PEEK) == b""
    except BlockingIOError:
        return False
    finally:
        sock.setblocking(True)


def test_releases_a_blocked_read_at_the_deadline(socket_pair: tuple[socket.socket, socket.socket]) -> None:
    client, _server = socket_pair  # the peer never sends anything, like a half-open connection

    started = time.monotonic()
    with ConnectionDeadline(client.fileno(), DEADLINE_SECONDS) as deadline:
        data = client.recv(1)  # would block forever without the deadline
    elapsed = time.monotonic() - started

    assert data == b""
    assert deadline.expired
    assert DEADLINE_SECONDS - 0.05 <= elapsed < UPPER_BOUND_SECONDS


def test_leaves_the_socket_intact_when_the_operation_finishes_in_time(
    socket_pair: tuple[socket.socket, socket.socket],
) -> None:
    client, server = socket_pair
    server.sendall(b"x")

    with ConnectionDeadline(client.fileno(), DEADLINE_SECONDS) as deadline:
        assert client.recv(1) == b"x"
    time.sleep(DEADLINE_SECONDS * 2)  # the timer must be cancelled, not merely late

    assert not deadline.expired
    assert not is_shut_down(client)
    server.sendall(b"y")
    assert client.recv(1) == b"y"


class LateTimer:
    """Stands in for threading.Timer: its callback runs only when the test calls fire().

    Like a real timer whose callback has already started when the block exits: cancel() cannot stop it.
    """

    def __init__(self) -> None:
        self.daemon = False
        self._callback: Callable[[], None] | None = None

    def __call__(self, interval: float, function: Callable[[], None]) -> "LateTimer":
        """Called in place of threading.Timer(interval, function)."""
        self._callback = function
        return self

    def start(self) -> None:
        pass

    def cancel(self) -> None:
        pass

    def join(self) -> None:
        pass

    def fire(self) -> None:
        assert self._callback is not None
        self._callback()


def test_expired_matches_the_socket_state_when_a_tiny_deadline_races_the_exit(
    socket_pair: tuple[socket.socket, socket.socket],
) -> None:
    """Racing a tiny deadline against exit: expired is reported exactly when the socket was shut down."""
    client, _server = socket_pair

    for _ in range(200):
        with ConnectionDeadline(client.fileno(), 0.0005) as deadline:
            pass
        assert deadline.expired == is_shut_down(client)
        if deadline.expired:
            return  # the socket is now shut down; the remaining iterations would prove nothing
    # Every exit won the race: the socket must still be usable.
    assert not is_shut_down(client)


def test_never_aborts_after_the_block_has_exited(
    socket_pair: tuple[socket.socket, socket.socket], monkeypatch: pytest.MonkeyPatch
) -> None:
    client, _server = socket_pair
    timer = LateTimer()
    monkeypatch.setattr(threading, "Timer", timer)

    with ConnectionDeadline(client.fileno(), DEADLINE_SECONDS) as deadline:
        pass
    timer.fire()

    assert not deadline.expired
    assert not is_shut_down(client)


def test_leaves_no_thread_behind(socket_pair: tuple[socket.socket, socket.socket]) -> None:
    client, _server = socket_pair
    threads_before = threading.active_count()

    with ConnectionDeadline(client.fileno(), DEADLINE_SECONDS):  # expires
        client.recv(1)
    # A fresh pair for the second guard: the first pair is shut down now.
    fresh, peer = socket.socketpair()
    with fresh, peer, ConnectionDeadline(fresh.fileno(), DEADLINE_SECONDS):  # cancelled in time
        pass

    assert threading.active_count() == threads_before
