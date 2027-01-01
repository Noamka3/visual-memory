"""A TCP proxy in front of PostgreSQL that can simulate a half-open connection.

While ``stall_queries`` is set, the proxy forwards the connection startup and
authentication normally, but once the client sends its first query message
(simple ``Q`` or extended ``P``) it silently stops forwarding in both directions,
exactly like a network partition after the connection was established. It keeps
reading from the client, so the test can tell when the client closed its socket.
"""

import socket
import threading
from collections.abc import Iterator
from contextlib import contextmanager

QUERY_MESSAGE_TYPES = (b"Q", b"P")
BUFFER_SIZE = 65536
ACCEPT_POLL_SECONDS = 0.1
THREAD_STOP_SECONDS = 5.0


def _release(sock: socket.socket) -> None:
    """Shut down, then close. On Linux, close() alone does not wake a thread blocked in recv()
    on the same socket (and sends no FIN while that call is in progress); shutdown() does."""
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass  # already disconnected or shut down
    sock.close()


class _ProxiedConnection:
    def __init__(self, client: socket.socket, upstream: socket.socket, stall_queries: bool) -> None:
        self.client = client
        self.upstream = upstream
        self.stall_queries = stall_queries
        self.stalled = threading.Event()
        self.client_closed = threading.Event()

    def client_to_upstream(self) -> None:
        try:
            while chunk := self.client.recv(BUFFER_SIZE):
                if self.stall_queries and chunk.startswith(QUERY_MESSAGE_TYPES):
                    self.stalled.set()
                if not self.stalled.is_set():
                    self.upstream.sendall(chunk)
        except OSError:
            pass
        finally:
            self.client_closed.set()
            _release(self.upstream)

    def upstream_to_client(self) -> None:
        try:
            while chunk := self.upstream.recv(BUFFER_SIZE):
                if not self.stalled.is_set():
                    self.client.sendall(chunk)
        except OSError:
            pass

    def close(self) -> None:
        for sock in (self.client, self.upstream):
            _release(sock)


class StallingProxy:
    def __init__(self, upstream_host: str, upstream_port: int, *, stall_queries: bool) -> None:
        self._upstream = (upstream_host, upstream_port)
        self._stall_queries = stall_queries
        self._server = socket.create_server(("127.0.0.1", 0))
        self._server.settimeout(ACCEPT_POLL_SECONDS)
        self._stop = threading.Event()
        self._connections: list[_ProxiedConnection] = []
        self._threads: list[threading.Thread] = []
        self._accept_thread = threading.Thread(target=self._accept_forever, daemon=True)

    @property
    def port(self) -> int:
        return self._server.getsockname()[1]

    @property
    def connection_count(self) -> int:
        return len(self._connections)

    def all_clients_closed(self, timeout: float) -> bool:
        return all(connection.client_closed.wait(timeout) for connection in self._connections)

    def start(self) -> None:
        self._accept_thread.start()

    def disconnect(self) -> None:
        """Cuts every connection. New ones are accepted as before."""
        for connection in self._connections:
            connection.close()

    def stop(self) -> None:
        self._stop.set()
        self._accept_thread.join()
        self.disconnect()
        self._server.close()
        # Fail loudly instead of hanging the test run if a forwarding thread cannot be stopped.
        stuck = 0
        for thread in self._threads:
            thread.join(THREAD_STOP_SECONDS)
            stuck += thread.is_alive()
        if stuck:
            raise RuntimeError(f"{stuck} proxy thread(s) did not stop within {THREAD_STOP_SECONDS}s")

    def _accept_forever(self) -> None:
        while not self._stop.is_set():
            try:
                client, _ = self._server.accept()
            except TimeoutError:
                continue
            upstream = socket.create_connection(self._upstream)
            connection = _ProxiedConnection(client, upstream, self._stall_queries)
            self._connections.append(connection)
            for target in (connection.client_to_upstream, connection.upstream_to_client):
                thread = threading.Thread(target=target, daemon=True)
                self._threads.append(thread)
                thread.start()


@contextmanager
def stalling_proxy(upstream_host: str, upstream_port: int, *, stall_queries: bool = True) -> Iterator[StallingProxy]:
    proxy = StallingProxy(upstream_host, upstream_port, stall_queries=stall_queries)
    proxy.start()
    try:
        yield proxy
    finally:
        proxy.stop()
